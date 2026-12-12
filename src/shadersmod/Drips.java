package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.struct.Bits;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Liquids;
import mindustry.content.StatusEffects;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Groups;
import mindustry.gen.Legsc;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.type.StatusEffect;
import mindustry.type.UnitType;
import mindustry.type.unit.MissileUnitType;
import mindustry.world.Tile;
import mindustry.world.blocks.environment.Floor;

/**
 * Стекание с юнитов того, чем они облиты (по дебаффу): мокрый — вода, в грязи — грязь, в нефти — нефть,
 * плавится — капли шлака (светятся и остывают), заморожен — криожидкость (иней на полу), иссушен/в спорах/
 * в коррозии — фиолетовый сок, споры, арцицит.
 *
 * Капля падает с края корпуса на землю. У авиации — с высоты: «земля» под летающим юнитом там, где его тень
 * (ваниль рисует тень со сдвигом (−12, −13) × высота), поэтому капля летит по диагонали от корпуса к тени.
 * На полу остаётся пятно (на жидкости — круг): след за юнитом. Чем быстрее юнит, тем сильнее «стряхивает».
 */
final class Drips{
    static final int cap = 1200;
    static final Drip[] ring = new Drip[cap];
    static int head, alive;

    static final int WATER = 0, MUD = 1, OIL = 2, SLAG = 3, CRYO = 4, SAP = 5, SPORE = 6, ACID = 7, KINDS = 8;

    /** Пятна на полу: над лужами/рудой, под осколками и ресурсами на земле. */
    static final float zStain = Layer.debris + 0.5f;
    static final float zStainGlow = Layer.debris + 0.6f;

    /** Цвет капли, цвет пятна (альфа — плотность), жизнь пятна (тики), частота (×). */
    static final Color[] dropColor = new Color[KINDS], stainColor = new Color[KINDS];
    static final float[] stainLife = {150f, 360f, 540f, 300f, 240f, 300f, 270f, 300f};
    static final float[] rate = {1f, 0.8f, 0.7f, 0.9f, 0.6f, 0.8f, 0.6f, 0.8f};

    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color tmp = new Color();
    static float amount, dt;

    static final class Drip{
        boolean active, landed;
        int kind;
        /** Точка на земле и смещение «над землёй» на полной высоте; h — доля высоты (1 → 0 при падении). */
        float x, y, hx, hy, h, vh, vx, vy;
        float size, life, lifetime, rot, layer;
    }

    private Drips(){}

    static void init(){
        for(int i = 0; i < cap; i++) ring[i] = new Drip();
        //цвета берём из игры, где есть: модовая перекраска жидкостей подхватится
        dropColor[WATER] = Liquids.water.color.cpy();
        dropColor[MUD] = StatusEffects.muddy.color.cpy();
        dropColor[OIL] = Liquids.oil.color.cpy();
        dropColor[SLAG] = Liquids.slag.color.cpy();
        dropColor[CRYO] = Liquids.cryofluid.color.cpy();
        dropColor[SAP] = Pal.sap.cpy();
        dropColor[SPORE] = Pal.spore.cpy();
        dropColor[ACID] = Liquids.arkycite.color.cpy();

        effects[WATER] = StatusEffects.wet;
        effects[MUD] = StatusEffects.muddy;
        effects[OIL] = StatusEffects.tarred;
        effects[SLAG] = StatusEffects.melting;
        effects[CRYO] = StatusEffects.freezing;
        effects[SAP] = StatusEffects.sapped;
        effects[SPORE] = StatusEffects.sporeSlowed;
        effects[ACID] = StatusEffects.corroded;

        //мокрое пятно реалистичнее как ТЁМНОЕ пятно на полу, а не голубое
        stainColor[WATER] = new Color(0.08f, 0.1f, 0.16f, 0.32f);
        stainColor[MUD] = tmp.set(dropColor[MUD]).cpy().a(0.62f);
        stainColor[OIL] = new Color(0.1f, 0.1f, 0.11f, 0.7f);
        stainColor[SLAG] = new Color(0.22f, 0.17f, 0.15f, 0.75f);
        stainColor[CRYO] = new Color(0.78f, 0.93f, 1f, 0.5f);
        stainColor[SAP] = tmp.set(dropColor[SAP]).cpy().a(0.5f);
        stainColor[SPORE] = tmp.set(dropColor[SPORE]).cpy().a(0.42f);
        stainColor[ACID] = tmp.set(dropColor[ACID]).cpy().a(0.5f);

        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] drips", t);
                clear();
            }
        });
    }

    static void clear(){
        for(Drip d : ring) d.active = false;
        alive = 0;
    }

    /** Эффект, от которого капает каждый вид (индекс = вид). */
    static final StatusEffect[] effects = new StatusEffect[KINDS];

    static Drip obtain(int kind){
        Drip d = ring[head];
        head = (head + 1) % cap;
        if(!d.active) alive++;
        d.active = true;
        d.landed = false;
        d.kind = kind;
        d.vx = d.vy = 0f;
        d.vh = 0f;
        d.h = 1f;
        d.life = 0f;
        d.rot = rand.random(360f);
        return d;
    }

    /**
     * Капля, падающая из точки (sx, sy) на высоте: ground — точка на земле под ней.
     * Для DeathFx (брызги расплава/сока) и для юнитов.
     */
    static Drip drop(int kind, float gx, float gy, float hx, float hy, float vx, float vy, float layer){
        Drip d = obtain(kind);
        d.x = gx;
        d.y = gy;
        d.hx = hx;
        d.hy = hy;
        d.vx = vx;
        d.vy = vy;
        d.layer = layer;
        d.size = rand.random(0.7f, 1.15f);
        d.lifetime = stainLife[kind] * rand.random(0.8f, 1.2f);
        return d;
    }

    /** Брызги во все стороны из точки (смерть юнита): n капель, разлёт speed, подброс up (в единицах высоты). */
    static void burst(int kind, float x, float y, int n, float speed, float up){
        if(amount(FxSettings.drips) <= 0f) return;
        for(int i = 0; i < n; i++){
            float ang = rand.random(360f), spd = rand.random(0.3f, 1f) * speed;
            Drip d = drop(kind, x, y, 0f, up * rand.random(0.5f, 1f), Mathf.cosDeg(ang) * spd, Mathf.sinDeg(ang) * spd, Layer.effect - 0.5f);
            d.size *= rand.random(1f, 1.5f);
            //брызги сначала летят вверх, потом падают
            d.h = 0.4f;
            d.vh = rand.random(0.04f, 0.08f);
        }
    }

    static float amount(String key){
        return Puffs.amount(key);
    }

    // ---------- источник: юниты в кадре ----------

    static final Cons<Unit> eachUnit = Drips::unit;

    static void unit(Unit u){
        if(u.dead) return;
        UnitType type = u.type;
        if(type == null || type instanceof MissileUnitType || !type.drawBody) return;
        if(u.inFogTo(Vars.player.team())) return;

        //битовая маска наложенных эффектов: быстрый отсев юнитов без эффектов
        Bits bits = u.statusBits();
        if(bits == null || bits.isEmpty()) return;
        float size = u.hitSize;
        float speed = u.vel.len();
        float base = 0.045f * Mathf.clamp(Mathf.sqrt(size / 8f), 0.7f, 3f) * amount * (1f + Math.min(speed, 3f) * 0.5f) * dt;
        for(int kind = 0; kind < KINDS; kind++){
            StatusEffect effect = effects[kind];
            if(effect == null || !bits.get(effect.id)) continue;
            //кончается эффект — и капает реже (жидкость «стекла»)
            float fresh = Mathf.clamp(u.getDuration(effect) / 120f, 0.35f, 1f);
            if(!rand.chance(base * rate[kind] * fresh)) continue;
            spawnFrom(u, kind, size);
        }
    }

    static void spawnFrom(Unit u, int kind, float size){
        //с края корпуса: случайная точка на эллипсе ~0.35 размера
        float ang = rand.random(360f), r = size * rand.random(0.2f, 0.38f);
        float sx = u.x + Mathf.cosDeg(ang) * r, sy = u.y + Mathf.sinDeg(ang) * r;
        float e = u.isFlying() ? u.elevation : 0f;
        float layer;
        float hx, hy;
        if(e > 0.05f){
            //земля под авиацией — у тени: ваниль сдвигает тень на (−12, −13) × высота
            hx = 12f * e;
            hy = 13f * e;
            layer = Layer.flyingUnitLow - 0.5f;
        }else{
            hx = 0f;
            hy = rand.random(1.2f, 2.6f);
            layer = (u instanceof Legsc ? Layer.legUnit : Layer.groundUnit) + 0.5f;
        }
        //капля уносится с юнитом (стряхивается назад по ходу движения)
        drop(kind, sx - hx, sy - hy, hx, hy, u.vel.x * 0.6f, u.vel.y * 0.6f, layer);
    }

    // ---------- обновление и отрисовка ----------

    static void update(Drip d){
        if(!d.landed){
            d.vh -= 0.0065f * dt * (d.hx == 0f && d.hy < 4f ? 6f : 1f);
            d.h += d.vh * dt;
            float drag = Math.max(0f, 1f - 0.02f * dt);
            d.vx *= drag;
            d.vy *= drag;
            d.x += d.vx * dt;
            d.y += d.vy * dt;
            if(d.h <= 0f) land(d);
            //не долетевшая за 3 секунды (застряла вне карты) — убрать
            if(!d.landed && (d.life += dt) > 180f) kill(d);
            return;
        }
        d.life += dt;
        if(d.life >= d.lifetime) kill(d);
    }

    static void kill(Drip d){
        if(!d.active) return;
        d.active = false;
        alive--;
    }

    static void land(Drip d){
        d.h = 0f;
        d.landed = true;
        d.life = 0f;
        Tile t = Vars.world.tileWorld(d.x, d.y);
        if(t == null){
            kill(d);
            return;
        }
        Floor f = t.floor();
        if(f != null && f.isLiquid){
            //в жидкость — круг, пятна нет
            Puffs.liquidColor(f, tmp);
            Puffs.ripple(d.x, d.y, 0.4f, 2.5f + d.size, tmp);
            kill(d);
            return;
        }
        if(t.build != null || t.solid()){
            //на крышу постройки/стену — пятно не оставляем (постройки рисуются поверх пола), только брызги
            if(d.kind != WATER) Puffs.drop(d.x, d.y, rand.random(360f), 0.2f, 0.6f, dropColor[d.kind]);
            kill(d);
        }
    }

    static void draw(){
        amount = amount(FxSettings.drips);
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        if(amount > 0f && dt > 0f && !Vars.state.isMenu()){
            Core.camera.bounds(view);
            Groups.unit.intersect(view.x - 24f, view.y - 24f, view.width + 48f, view.height + 48f, eachUnit);
        }
        if(alive <= 0) return;

        boolean show = FxSettings.on();
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(24f);
        TextureRegion soft = Puffs.soft();
        boolean lights = Vars.state.rules.lighting;

        for(int i = 0; i < cap; i++){
            Drip d = ring[i];
            if(!d.active) continue;
            if(dt > 0f) update(d);
            if(!d.active || !show || !view.contains(d.x, d.y)) continue;
            Color c = dropColor[d.kind];

            if(!d.landed){
                float px = d.x + d.hx * d.h, py = d.y + d.hy * d.h;
                Draw.z(d.layer);
                Draw.color(Mathf.lerp(c.r, 1f, 0.15f), Mathf.lerp(c.g, 1f, 0.15f), Mathf.lerp(c.b, 1f, 0.15f), 0.9f);
                //вытянутая по скорости падения капля
                float stretch = 1f + Math.min(1.6f, Math.abs(d.vh) * 40f);
                Fill.rect(px, py, d.size * 0.9f, d.size * stretch, 0f);
                if(d.kind == SLAG){
                    Draw.z(Puffs.zGlow);
                    Draw.blend(Blending.additive);
                    Draw.color(1f, 0.7f, 0.35f, 0.8f);
                    Draw.rect(soft, px, py, d.size * 4f, d.size * 4f);
                    Draw.blend();
                }
                continue;
            }

            //пятно: быстро растекается (8 тиков), долго сохнет; сохнет «к краям» — уменьшается
            float fin = d.life / d.lifetime;
            float spread = Mathf.clamp(d.life / 8f);
            float fade = 1f - fin * fin;
            float rad = d.size * (2.2f + spread * 1.6f) * (1f - fin * 0.35f);
            Color sc = stainColor[d.kind];
            Draw.z(zStain);
            if(d.kind == SLAG){
                //расплав: сначала раскалённый, остывает до тёмной корки
                float heat = Mathf.clamp(1f - fin * 1.8f);
                Draw.color(Mathf.lerp(sc.r, 1f, heat), Mathf.lerp(sc.g, 0.62f, heat), Mathf.lerp(sc.b, 0.3f, heat), sc.a * fade);
                Draw.rect(soft, d.x, d.y, rad * 2f, rad * 1.7f, d.rot);
                if(heat > 0.02f){
                    Draw.z(zStainGlow);
                    Draw.blend(Blending.additive);
                    Draw.color(1f, 0.55f, 0.2f, heat * 0.7f);
                    Draw.rect(soft, d.x, d.y, rad * 2.6f, rad * 2.3f, d.rot);
                    Draw.blend();
                    if(lights && (i & 3) == 0) Drawf.light(d.x, d.y, rad * 5f, dropColor[SLAG], 0.6f * heat);
                }
            }else{
                Draw.color(sc.r, sc.g, sc.b, sc.a * fade);
                Draw.rect(soft, d.x, d.y, rad * 2f, rad * 1.7f, d.rot);
                if(d.kind == OIL || d.kind == CRYO){
                    //блик: нефтяная плёнка и иней блестят
                    Draw.color(1f, 1f, 1f, (d.kind == OIL ? 0.08f : 0.22f) * fade);
                    Draw.rect(soft, d.x - rad * 0.25f, d.y + rad * 0.25f, rad * 0.8f, rad * 0.6f, d.rot);
                }
            }
        }

        Draw.reset();
        Draw.z(z);
    }
}
