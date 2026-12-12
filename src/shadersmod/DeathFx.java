package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.StatusEffects;
import mindustry.entities.bullet.*;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.UnitBulletDestroyEvent;
import mindustry.game.EventType.UnitDamageEvent;
import mindustry.game.EventType.UnitDestroyEvent;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Team;
import mindustry.gen.Bullet;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;
import mindustry.world.Tile;

/**
 * Особая гибель юнита — по типу снаряда, который его добил:
 *  - KINETIC (обычные пули): куски уносит по направлению выстрела, сноп искр;
 *  - PIERCE (рельса, точечные, шрапнель, мощные пробивающие): куски веером ЗА юнита, плоско, линия искр;
 *  - BLAST (артиллерия, бомбы, ракеты со взрывом): больше кусков, разлёт дальше и выше, кольцо пыли цвета пола, угли, дым;
 *  - BURN (огонь, шлак, поджигающие, юнит горел): обугленные куски, долго тлеют; на месте — догорающий огонь;
 *  - MELT (лазеры): мало кусков, раскалены добела и долго светятся, брызги расплава, застывающие на полу;
 *  - SHOCK (молнии, ЭМИ, шок): синий жар, по обломкам ещё ~секунду бегают разряды;
 *  - FREEZE (крио, юнит был заморожен): много ледяных осколков, без жара, долго скользят; морозный пар;
 *  - SAP (иссушение): иссохшие фиолетовые куски падают почти на месте, фиолетовый дым и капли сока.
 *
 * Порядок событий в движке: при смертельном попадании СНАЧАЛА приходит UnitDestroyEvent (юнит уже убит),
 * и только ПОТОМ UnitDamageEvent / UnitBulletDestroyEvent с добившим снарядом. Поэтому гибель запоминаем
 * («снимок» юнита), а разлёт делаем в отрисовке того же кадра, когда снаряд уже известен.
 * Последние попадания храним в маленькой таблице по id юнита (на клиенте сети UnitBulletDestroyEvent может не быть).
 * Ползунок «Особые смерти» = 0 → обычный разлёт кусков, как раньше.
 */
final class DeathFx{
    static final int STD = -1, KINETIC = 0, PIERCE = 1, BLAST = 2, BURN = 3, MELT = 4, SHOCK = 5, FREEZE = 6, SAP = 7;

    // ---------- последние попадания ----------

    static final int hcap = 2048, hmask = hcap - 1;
    static final int[] hId = new int[hcap];
    static final BulletType[] hType = new BulletType[hcap];
    static final float[] hTime = new float[hcap], hRot = new float[hcap];
    /** Попадание старше этого (тики) к смерти не относим: юнит мог умереть от горения/падения. */
    static final float hitWindow = 360f;

    // ---------- отложенные гибели ----------

    static final int pcap = 64;
    static final Pending[] pending = new Pending[pcap];
    static int pendingCount;

    static final class Pending{
        boolean active;
        UnitType type;
        /** Команда погибшего: куски перекрашивают цветные вставки (в иконке они запечены под sharded). */
        Team team;
        int id;
        float x, y, rot, size, z0, vx, vy;
        boolean burning, melting, freezing, shocked, sapped, wet;
    }

    // ---------- эмиттеры (догорающий огонь, разряды) ----------

    static final int ecap = 64;
    static final Emitter[] emitters = new Emitter[ecap];
    static int ehead, ealive;

    static final class Emitter{
        boolean active;
        int kind;
        float x, y, size, life, lifetime, seed;
    }

    static final Shards.Style style = new Shards.Style();
    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color tmp = new Color();
    static final Color fire = Color.valueOf("ffa64d"), shock = Color.valueOf("8fc4ff"), sapC = Color.valueOf("8f5fd6"), frost = Color.valueOf("bfe9ff");

    private DeathFx(){}

    static void init(){
        for(int i = 0; i < pcap; i++) pending[i] = new Pending();
        for(int i = 0; i < ecap; i++) emitters[i] = new Emitter();
        java.util.Arrays.fill(hId, -1);

        Events.on(UnitDamageEvent.class, e -> hit(e.unit, e.bullet));
        Events.on(UnitBulletDestroyEvent.class, e -> hit(e.unit, e.bullet));
        Events.on(UnitDestroyEvent.class, e -> {
            try{
                onDestroy(e.unit);
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] unit death", t);
            }
        });
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] death fx", t);
                clear();
            }
        });
    }

    static void clear(){
        for(Pending p : pending) p.active = false;
        pendingCount = 0;
        for(Emitter e : emitters) e.active = false;
        ealive = 0;
        java.util.Arrays.fill(hId, -1);
        java.util.Arrays.fill(hType, null);
    }

    static void hit(Unit unit, Bullet bullet){
        if(unit == null || bullet == null || bullet.type == null) return;
        int i = unit.id & hmask;
        hId[i] = unit.id;
        hType[i] = bullet.type;
        hTime[i] = Time.time;
        hRot[i] = bullet.rotation();
    }

    static float amount(){
        return Puffs.amount(FxSettings.deaths);
    }

    static void onDestroy(Unit unit){
        //снимок нужен, только если куски вообще будут (те же проверки: туман, кадр, ракеты-юниты)
        if(!Shards.canShatter(unit)) return;
        Pending p = null;
        for(Pending q : pending){
            if(!q.active){
                p = q;
                break;
            }
        }
        if(p == null){
            //переполнение (массовая гибель) — без особого эффекта, сразу обычные куски
            shatter(unit.type, unit.team, unit.x, unit.y, unit.rotation, unit.hitSize, z0(unit), unit.vel.x, unit.vel.y, Shards.std);
            return;
        }
        p.active = true;
        pendingCount++;
        p.type = unit.type;
        p.team = unit.team;
        p.id = unit.id;
        p.x = unit.x;
        p.y = unit.y;
        p.rot = unit.rotation;
        p.size = unit.hitSize;
        p.z0 = z0(unit);
        p.vx = unit.vel.x;
        p.vy = unit.vel.y;
        p.burning = unit.hasEffect(StatusEffects.burning);
        p.melting = unit.hasEffect(StatusEffects.melting);
        p.freezing = unit.hasEffect(StatusEffects.freezing);
        p.shocked = unit.hasEffect(StatusEffects.shocked) || unit.hasEffect(StatusEffects.electrified);
        p.sapped = unit.hasEffect(StatusEffects.sapped);
        p.wet = unit.hasEffect(StatusEffects.wet);
    }

    static float z0(Unit unit){
        return unit.isFlying() ? 2f + unit.elevation * 6f : 1f;
    }

    static void shatter(UnitType type, Team team, float x, float y, float rot, float size, float z0, float vx, float vy, Shards.Style st){
        Shards.onUnit(type, team, x, y, rot, size, z0, vx, vy, st);
    }

    /** Класс гибели по добившему снаряду (null — неизвестен) и эффектам на юните. */
    static int classify(BulletType b, Pending p){
        int k = STD;
        if(b != null){
            if(b instanceof SapBulletType || b.status == StatusEffects.sapped) k = SAP;
            else if(b instanceof LiquidBulletType lb && lb.liquid != null && lb.liquid.temperature <= 0.35f) k = FREEZE;
            else if(b instanceof LiquidBulletType lb && lb.liquid != null && lb.liquid.temperature >= 0.9f) k = BURN;
            else if(b instanceof LaserBulletType || b instanceof ContinuousLaserBulletType || b instanceof PointLaserBulletType || b instanceof LaserBoltBulletType) k = MELT;
            else if(b instanceof LightningBulletType || b instanceof EmpBulletType || b.status == StatusEffects.shocked || b.status == StatusEffects.electrified) k = SHOCK;
            else if(b instanceof FireBulletType || b instanceof ContinuousFlameBulletType || b.makeFire || b.incendAmount > 0 || b.status == StatusEffects.burning || b.status == StatusEffects.melting) k = BURN;
            else if(b.status == StatusEffects.freezing) k = FREEZE;
            else if(b instanceof RailBulletType || b instanceof PointBulletType || b instanceof ShrapnelBulletType || (b.pierce && b.damage >= 120f)) k = PIERCE;
            else if(b instanceof ExplosionBulletType || b instanceof ArtilleryBulletType || b instanceof BombBulletType
                || (b.splashDamageRadius >= 12f && b.splashDamage >= Math.max(b.damage, 1f) * 0.8f)) k = BLAST;
            else k = KINETIC;
        }
        //обычная пуля по уже замороженному/горящему юниту — смерть «по состоянию»: он рассыпается льдом / сгорает
        if(k == STD || k == KINETIC){
            if(p.freezing) k = FREEZE;
            else if(p.burning || p.melting) k = BURN;
            else if(p.sapped) k = SAP;
            else if(k == STD && p.shocked) k = SHOCK;
        }
        return k;
    }

    // ---------- разлёт ----------

    static void resolve(Pending p){
        float a = amount();
        int i = p.id & hmask;
        BulletType b = null;
        float shotRot = p.rot;
        if(hId[i] == p.id && Time.time - hTime[i] <= hitWindow){
            b = hType[i];
            shotRot = hRot[i];
        }
        int kind = a <= 0f ? STD : classify(b, p);
        Shards.Style st = kind == STD ? Shards.std : style.reset();
        float x = p.x, y = p.y, size = p.size;
        float big = Mathf.clamp(Mathf.sqrt(size / 8f), 0.7f, 3.2f);
        //сила удара: у тяжёлых снарядов куски улетают дальше
        float dmg = b == null ? 10f : Math.max(b.damage, 0f) + Math.max(b.splashDamage, 0f) * 0.5f;
        float punch = Mathf.clamp(0.7f + Mathf.log(10f, 1f + dmg) * 0.35f, 0.7f, 1.7f);

        switch(kind){
            case KINETIC -> {
                st.push = 0.9f * punch;
                st.pushAngle = shotRot;
                sparks(x, y, shotRot, 60f, Math.round(6 * big * Math.min(a, 1.5f)), 1.2f, 2.6f, 1f, 0.85f, 0.5f);
            }
            case PIERCE -> {
                st.push = 2.6f * punch;
                st.pushAngle = shotRot;
                st.count = 0.7f;
                st.lift = 0.45f;
                st.speed = 0.75f;
                //линия искр: «прошило насквозь»
                sparks(x, y, shotRot, 14f, Math.round(10 * big * Math.min(a, 1.5f)), 2f, 4.5f, 1f, 0.95f, 0.8f);
                sparks(x, y, shotRot + 180f, 25f, Math.round(3 * big), 0.8f, 1.6f, 1f, 0.8f, 0.45f);
            }
            case BLAST -> {
                st.count = 1.5f;
                st.speed = 1.9f;
                st.lift = 1.7f;
                st.heat = 1.3f;
                blast(x, y, size, big, a);
            }
            case BURN -> {
                st.tint(0.45f, 0.38f, 0.34f);
                st.heat = 1.2f;
                st.heatLife = 3f;
                st.hot(1f, 0.35f, 0.08f);
                emitter(BURN, x, y, size, 150f + size * 3f);
                embers(x, y, size, Math.round(8 * big * Math.min(a, 1.5f)), 1f, 0.5f, 0.15f);
            }
            case MELT -> {
                st.count = 0.55f;
                st.heat = 1.6f;
                st.heatLife = 4f;
                st.hot(1f, 0.85f, 0.55f);
                st.tint(0.9f, 0.7f, 0.55f);
                Drips.burst(Drips.SLAG, x, y, Math.round(8 * big * Math.min(a, 1.5f)), 1.4f, 7f + size * 0.2f);
                sparks(x, y, shotRot, 180f, Math.round(5 * big), 0.8f, 2f, 1f, 0.95f, 0.75f);
            }
            case SHOCK -> {
                st.hot(0.45f, 0.7f, 1f);
                st.heatLife = 0.35f;
                emitter(SHOCK, x, y, size, 70f + size);
                for(int k = 0, n = Math.round(9 * big * Math.min(a, 1.5f)); k < n; k++){
                    Puffs.Puff s = Puffs.spark(x + rand.range(size * 0.2f), y + rand.range(size * 0.2f), rand.random(360f), rand.random(1.2f, 3.2f), rand.random(8f, 16f));
                    Puffs.color(s, 0.6f, 0.82f, 1f, 1f);
                }
            }
            case FREEZE -> {
                st.count = 1.7f;
                st.speed = 1.2f;
                st.lift = 0.8f;
                st.heat = 0f;
                st.slide = 3f;
                st.tint(0.9f, 1f, 1.15f);
                st.mix(0.75f, 0.92f, 1f, 0.45f);
                frost(x, y, size, big, a);
            }
            case SAP -> {
                st.tint(0.62f, 0.5f, 0.7f);
                st.mix(0.45f, 0.3f, 0.65f, 0.25f);
                st.speed = 0.55f;
                st.lift = 0.45f;
                st.heat = 0f;
                sapSmoke(x, y, size, big, a);
                Drips.burst(Drips.SAP, x, y, Math.round(6 * big * Math.min(a, 1.5f)), 0.7f, 5f);
            }
            default -> {}
        }
        shatter(p.type, p.team, x, y, p.rot, size, p.z0, p.vx, p.vy, st);
        //мокрый юнит при любой смерти разбрызгивает воду
        if(p.wet && kind != STD) Drips.burst(Drips.WATER, x, y, Math.round(4 * big), 1f, 5f);
    }

    static void sparks(float x, float y, float ang, float spread, int n, float smin, float smax, float r, float g, float b){
        for(int k = 0; k < n; k++){
            Puffs.Puff s = Puffs.spark(x, y, ang + rand.range(spread), rand.random(smin, smax), rand.random(8f, 15f));
            Puffs.color(s, r, g * rand.random(0.9f, 1f), b * rand.random(0.8f, 1.1f), 1f);
        }
    }

    static void embers(float x, float y, float size, int n, float r, float g, float b){
        for(int k = 0; k < n; k++){
            Puffs.Puff p = Puffs.obtain(Puffs.EMBER, x + rand.range(size * 0.3f), y + rand.range(size * 0.3f), rand.random(30f, 60f), Puffs.zGlow);
            float ang = rand.random(360f), spd = rand.random(0.3f, 1.4f);
            p.vx = Mathf.cosDeg(ang) * spd;
            p.vy = Mathf.sinDeg(ang) * spd + 0.15f;
            p.drag = 0.04f;
            p.r0 = rand.random(0.8f, 1.4f);
            p.r1 = rand.random(1.8f, 3f);
            Puffs.color(p, r, g * rand.random(0.8f, 1.2f), b, 0.9f);
        }
    }

    static void blast(float x, float y, float size, float big, float a){
        Tile t = Vars.world.tileWorld(x, y);
        //кольцо пыли цвета пола (на жидкости — круги и брызги вместо пыли)
        if(t != null && t.floor().isLiquid){
            Puffs.liquidColor(t.floor(), tmp);
            Puffs.ripple(x, y, size * 0.3f, size * 1.4f + 8f, tmp);
            for(int k = 0; k < 6; k++) Puffs.drop(x, y, rand.random(360f), rand.random(0.5f, 1.3f), rand.random(1.2f, 2.2f), tmp);
        }else{
            Puffs.floorColor(t == null ? null : t.floor(), tmp);
            int n = Math.round(10 * Math.min(a, 1.5f));
            for(int k = 0; k < n; k++){
                float ang = k * 360f / n + rand.range(12f);
                Puffs.dust(x + Mathf.cosDeg(ang) * size * 0.3f, y + Mathf.sinDeg(ang) * size * 0.3f, ang, Math.round(big * 2f), tmp, 0.55f);
            }
        }
        embers(x, y, size, Math.round(10 * big * Math.min(a, 1.5f)), 1f, 0.55f, 0.18f);
        for(int k = 0, n = Math.round(3 * big); k < n; k++){
            Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, x + rand.range(size * 0.3f), y + rand.range(size * 0.3f), rand.random(80f, 130f), Puffs.zSmokeGround);
            p.vx = rand.range(0.2f) + 0.08f;
            p.vy = rand.range(0.2f) + 0.2f;
            p.drag = 0.015f;
            p.r0 = 3f + size * 0.15f;
            p.r1 = 8f + size * 0.6f;
            float g = rand.random(0.28f, 0.4f);
            Puffs.color(p, g, g * 0.95f, g * 0.92f, 0.7f);
        }
    }

    static void frost(float x, float y, float size, float big, float a){
        for(int k = 0, n = Math.round(5 * big * Math.min(a, 1.5f)); k < n; k++){
            Puffs.dust(x + rand.range(size * 0.3f), y + rand.range(size * 0.3f), rand.random(360f), Math.round(big * 1.5f), frost, 0.5f);
        }
        //ледяные блёстки: медленные бледно-голубые искры
        for(int k = 0, n = Math.round(8 * big * Math.min(a, 1.5f)); k < n; k++){
            Puffs.Puff s = Puffs.spark(x + rand.range(size * 0.25f), y + rand.range(size * 0.25f), rand.random(360f), rand.random(0.4f, 1.2f), rand.random(18f, 30f));
            Puffs.color(s, 0.8f, 0.95f, 1f, 1f);
            s.r0 = rand.random(1f, 1.8f);
        }
    }

    static void sapSmoke(float x, float y, float size, float big, float a){
        for(int k = 0, n = Math.round(4 * big * Math.min(a, 1.5f)); k < n; k++){
            Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, x + rand.range(size * 0.25f), y + rand.range(size * 0.25f), rand.random(70f, 110f), Puffs.zSmokeGround);
            p.vx = rand.range(0.15f) + 0.05f;
            p.vy = rand.range(0.15f) + 0.15f;
            p.drag = 0.02f;
            p.r0 = 2f + size * 0.12f;
            p.r1 = 6f + size * 0.45f;
            Puffs.color(p, sapC.r * 0.7f, sapC.g * 0.7f, sapC.b * 0.75f, 0.6f);
        }
    }

    static void emitter(int kind, float x, float y, float size, float lifetime){
        Emitter e = emitters[ehead];
        ehead = (ehead + 1) % ecap;
        if(!e.active) ealive++;
        e.active = true;
        e.kind = kind;
        e.x = x;
        e.y = y;
        e.size = size;
        e.life = 0f;
        e.lifetime = lifetime;
        e.seed = rand.random(1000f);
    }

    // ---------- кадр ----------

    static void draw(){
        //гибели этого кадра: снаряд к этому моменту уже известен (события о нём пришли после UnitDestroyEvent)
        if(pendingCount > 0){
            for(Pending p : pending){
                if(!p.active) continue;
                p.active = false;
                pendingCount--;
                try{
                    resolve(p);
                }catch(Throwable t){
                    arc.util.Log.err("[VFX+] unit death fx", t);
                }
            }
            pendingCount = 0;
        }

        if(ealive <= 0) return;
        float dt = Vars.state.isPaused() ? 0f : Time.delta;
        boolean show = FxSettings.on();
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(40f);
        boolean lights = Vars.state.rules.lighting;
        TextureRegion soft = Puffs.soft();

        for(Emitter e : emitters){
            if(!e.active) continue;
            e.life += dt;
            if(e.life >= e.lifetime){
                e.active = false;
                ealive--;
                continue;
            }
            if(!show || !view.contains(e.x, e.y)) continue;
            float fin = e.life / e.lifetime, fout = 1f - fin;
            float big = Mathf.clamp(Mathf.sqrt(e.size / 8f), 0.7f, 3.2f);

            if(e.kind == BURN){
                //догорающий огонь: язычки (аддитивные угольки вверх) + чёрный дым; к концу слабеет
                float r = e.size * 0.3f;
                if(dt > 0f && rand.chance(0.45f * big * fout * dt)){
                    Puffs.Puff p = Puffs.obtain(Puffs.EMBER, e.x + rand.range(r), e.y + rand.range(r), rand.random(18f, 32f), Puffs.zGlow);
                    p.vx = rand.range(0.1f) + Atmos.windX * 0.3f;
                    p.vy = rand.random(0.2f, 0.45f) + Atmos.windY * 0.3f;
                    p.drag = 0.02f;
                    p.r0 = rand.random(1.4f, 2.4f) * (0.6f + fout * 0.4f);
                    p.r1 = p.r0 * rand.random(1.4f, 2.2f);
                    Puffs.color(p, 1f, rand.random(0.45f, 0.65f), 0.12f, 0.85f);
                }
                if(dt > 0f && rand.chance(0.09f * big * dt)){
                    Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, e.x + rand.range(r), e.y + rand.range(r), rand.random(80f, 120f), Puffs.zSmokeGround);
                    p.vx = rand.range(0.05f) + 0.08f;
                    p.vy = rand.random(0.15f, 0.3f);
                    p.drag = 0.01f;
                    p.r0 = 2f + e.size * 0.08f;
                    p.r1 = 6f + e.size * 0.4f;
                    float g = rand.random(0.18f, 0.3f);
                    Puffs.color(p, g, g, g, 0.5f + 0.2f * fout);
                }
                //раскалённое пятно под огнём
                Draw.z(Layer.debris + 1.6f);
                Draw.blend(Blending.additive);
                Draw.color(1f, 0.45f, 0.12f, 0.35f * fout * (0.8f + 0.2f * Mathf.absin(Time.time + e.seed, 4f, 1f)));
                Draw.rect(soft, e.x, e.y, e.size * 1.3f, e.size * 1.3f);
                Draw.blend();
                if(lights) Drawf.light(e.x, e.y, 20f + e.size * 1.5f, fire, 0.7f * fout);
            }else if(e.kind == SHOCK){
                //разряды: ломаная из нескольких звеньев между случайными точками обломков, меняется каждые 3 тика
                int step = (int)((e.life + e.seed) / 3f);
                rand.setSeed(step * 7919L + (long)e.seed);
                Draw.z(Puffs.zGlow);
                Draw.blend(Blending.additive);
                int arcs = 1 + (int)(big * fout * 1.5f);
                float r = e.size * 0.55f;
                for(int k = 0; k < arcs; k++){
                    if(rand.chance(0.35f)) continue;
                    float ax = e.x + rand.range(r), ay = e.y + rand.range(r);
                    float bx = e.x + rand.range(r), by = e.y + rand.range(r);
                    drawArc(ax, ay, bx, by, 0.75f * fout + 0.25f);
                }
                Draw.blend();
                rand.setSeed(Time.nanos());
                if(lights) Drawf.light(e.x, e.y, 18f + e.size, shock, 0.5f * fout * Mathf.absin(Time.time, 1.5f, 1f));
                if(dt > 0f && rand.chance(0.2f * fout * dt)){
                    Puffs.Puff s = Puffs.spark(e.x + rand.range(r), e.y + rand.range(r), rand.random(360f), rand.random(0.8f, 2f), rand.random(6f, 10f));
                    Puffs.color(s, 0.6f, 0.82f, 1f, 1f);
                }
            }
        }

        Draw.reset();
        Draw.z(z);
    }

    /** Молния: ломаная из 4–6 звеньев с поперечным разбросом, белое ядро + синий ореол. */
    static void drawArc(float ax, float ay, float bx, float by, float alpha){
        int segs = rand.random(4, 6);
        float len = Mathf.dst(ax, ay, bx, by);
        float nx = -(by - ay) / Math.max(len, 0.01f), ny = (bx - ax) / Math.max(len, 0.01f);
        float px = ax, py = ay;
        for(int s = 1; s <= segs; s++){
            float t = s / (float)segs;
            float off = s == segs ? 0f : rand.range(len * 0.18f);
            float qx = Mathf.lerp(ax, bx, t) + nx * off, qy = Mathf.lerp(ay, by, t) + ny * off;
            Draw.color(shock.r, shock.g, shock.b, 0.45f * alpha);
            Lines.stroke(2.2f);
            Lines.line(px, py, qx, qy);
            Draw.color(1f, 1f, 1f, 0.9f * alpha);
            Lines.stroke(0.8f);
            Lines.line(px, py, qx, qy);
            px = qx;
            py = qy;
        }
    }
}
