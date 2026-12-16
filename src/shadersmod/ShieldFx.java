package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.gl.Shader;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.IntMap;
import arc.struct.IntSet;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.entities.abilities.Ability;
import mindustry.entities.abilities.ForceFieldAbility;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.gen.Drawc;
import mindustry.gen.EffectState;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.world.Block;
import mindustry.world.blocks.defense.BaseShield;
import mindustry.world.blocks.defense.ForceProjector;

/**
 * Силовые щиты (силовое поле, щиты юнитов, щит-проекторы карт): круги по куполу от попаданий, накал и трещины при
 * перегрузке, разлёт на осколки при пробое и преломление картинки под куполом (uniform'ы для sfx-composite.frag).
 * Только картинка: всё читается из состояния, которое клиент и так знает.
 *
 * Попадания ловим по эффекту поглощения (Fx.absorb и absorbEffect блока): отдельного события у щитов нет,
 * а пуля к этому моменту уже удалена. Выключенные в игре эффекты = нет и кругов.
 *
 * Свои рисунки кладём выше окна щитов (125±1): иначе они попали бы в буфер ванильного шейдера щита
 * и получили бы его обводку.
 */
final class ShieldFx{
    /** Куполов с преломлением и колец-сдвигов — столько же, сколько в шейдере. */
    static final int maxLens = 12, maxDistort = 6;
    static final int maxRipples = 48, maxShards = 700;
    static final float zFx = Layer.shields + 1.6f;
    static final float rippleLife = 34f;

    /** Что помним о щите между кадрами. */
    static final class Shield{
        Object owner;
        float x, y, r, rot;
        int sides;
        /** Перегрузка 0..1 (у силового поля — накопленный урон, у юнита — нехватка щита после недавних попаданий). */
        float heat;
        /** Недавно попадали: 1 → 0. */
        float hit;
        float prevAmount;
        boolean up;
        long frame = -10;
        int seed;
        final Color color = new Color();
    }

    static final class Ripple{
        Shield s;
        /** Точка относительно центра: щит юнита едет — круг едет с ним. */
        float ox, oy, age, maxR;
    }

    static final class Shard{
        boolean active;
        float x, y, vx, vy, rot, spin, size, life, lifetime;
        float r, g, b;
    }

    static final class Break{
        float x, y, r, age;
        final Color color = new Color();
    }

    static final IntMap<Shield> buildings = new IntMap<>(), units = new IntMap<>();
    /** Щиты этого кадра (в кадре и подняты). */
    static final Seq<Shield> visible = new Seq<>();
    static final Seq<Ripple> ripples = new Seq<>();
    static final Seq<Break> breaks = new Seq<>();
    static final Shard[] shards = new Shard[maxShards];
    static int shardHead;

    static final Seq<Block> shieldBlocks = new Seq<>();
    static final ObjectSet<Effect> absorbEffects = new ObjectSet<>();
    static final IntSet seen = new IntSet();
    static boolean content;

    static final Rect view = new Rect();
    static final Color tmp = new Color(), tmp2 = new Color();
    static final Color hot = Color.valueOf("ff7a1f"), white = new Color(1f, 1f, 1f, 1f);
    static java.lang.reflect.Field radiusScale;

    static long frame;
    static float amount, refract, dt, sweep;

    // то, что уйдёт в шейдер
    static int lensCount, distortCount;
    static final float[] lx = new float[maxLens], ly = new float[maxLens], lr = new float[maxLens], lk = new float[maxLens],
        lrot = new float[maxLens], lsides = new float[maxLens], lheat = new float[maxLens],
        lcr = new float[maxLens], lcg = new float[maxLens], lcb = new float[maxLens];
    static final float[] dx = new float[maxDistort], dy = new float[maxDistort], dr = new float[maxDistort], ds = new float[maxDistort];
    static final String[] lensNames = names("u_sh[", maxLens), paramNames = names("u_shP[", maxLens),
        colorNames = names("u_shC[", maxLens), ripNames = names("u_rip[", maxDistort);

    private ShieldFx(){}

    private static String[] names(String base, int n){
        String[] r = new String[n];
        for(int i = 0; i < n; i++) r[i] = base + i + "]";
        return r;
    }

    static void init(){
        for(int i = 0; i < maxShards; i++) shards[i] = new Shard();
        try{
            radiusScale = ForceFieldAbility.class.getDeclaredField("radiusScale");
            radiusScale.setAccessible(true);
        }catch(Throwable t){
            Log.err("[VFX+] unit shield radius is not readable", t);
        }
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                Log.err("[VFX+] shield fx", t);
                clear();
            }
        });
    }

    static void clear(){
        buildings.clear();
        units.clear();
        visible.clear();
        ripples.clear();
        breaks.clear();
        seen.clear();
        for(Shard s : shards) s.active = false;
        lensCount = distortCount = 0;
    }

    static void draw(){
        lensCount = distortCount = 0;
        visible.clear();
        amount = Puffs.amount(FxSettings.shields);
        refract = Puffs.amount(FxSettings.refract);
        if(Vars.state.isMenu() || (amount <= 0f && refract <= 0f)) return;
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        frame++;
        Core.camera.bounds(view);
        if(!content) scanContent();

        float z = Draw.z();
        collectBuildings();
        collectUnits();
        if(amount > 0f){
            hits();
            Draw.z(zFx);
            for(Shield s : visible) overload(s);
            drawRipples();
            drawShards();
        }
        drawBreaks();
        if(refract > 0f) lenses();
        Draw.reset();
        Draw.z(z);

        sweep += dt;
        if(sweep > 600f){
            sweep = 0f;
            prune(buildings);
            prune(units);
        }
        if(seen.size > 4000) seen.clear();
    }

    static void prune(IntMap<Shield> map){
        var it = map.values();
        while(it.hasNext()){
            if(frame - it.next().frame > 900) it.remove();
        }
    }

    static void scanContent(){
        content = true;
        absorbEffects.add(Fx.absorb);
        for(Block b : Vars.content.blocks()){
            if(b instanceof ForceProjector f){
                shieldBlocks.add(b);
                absorbEffects.add(f.absorbEffect);
            }else if(b instanceof BaseShield){
                shieldBlocks.add(b);
            }
        }
    }

    // ---------- что сейчас на поле ----------

    static void collectBuildings(){
        for(TeamData data : Vars.state.teams.present){
            for(Block block : shieldBlocks){
                Seq<Building> list = data.getBuildings(block);
                for(int i = 0; i < list.size; i++){
                    Building b = list.get(i);
                    if(b instanceof ForceProjector.ForceBuild f){
                        ForceProjector p = (ForceProjector)b.block;
                        float max = p.shieldHealth + p.phaseShieldBoost * f.phaseHeat;
                        float heat = max > 0f ? Mathf.clamp(f.buildup / max) : 0f;
                        building(b, f.realRadius(), p.sides, p.shieldRotation, heat, f.broken);
                    }else if(b instanceof BaseShield.BaseShieldBuild s){
                        building(b, s.radius(), ((BaseShield)b.block).sides, 0f, 0f, s.broken);
                    }
                }
            }
        }
    }

    static void building(Building b, float radius, int sides, float rot, float heat, boolean broken){
        boolean near = near(b.x, b.y, Math.max(radius, 80f) + 40f);
        Shield s = buildings.get(b.id);
        if(!near && s == null) return;
        if(s == null || s.owner != b){
            s = new Shield();
            s.owner = b;
            s.seed = b.id * 31 + 7;
            buildings.put(b.id, s);
        }
        boolean fresh = s.frame < frame - 1;
        s.frame = frame;
        boolean up = !broken && radius > 4f;
        boolean fogged = b.inFogTo(Vars.player.team());
        if(!fresh && s.up && broken && near && !fogged) shatter(s);
        s.up = up;
        if(!up) return;
        s.x = b.x;
        s.y = b.y;
        s.r = radius;
        s.sides = Math.max(3, sides);
        s.rot = rot;
        s.heat = heat;
        s.hit = Math.max(0f, s.hit - dt / 30f);
        s.color.set(b.team.color);
        if(near && !fogged) visible.add(s);
    }

    static void collectUnits(){
        for(Unit u : Groups.unit){
            Ability[] list = u.abilities;
            for(int i = 0; i < list.length; i++){
                if(list[i] instanceof ForceFieldAbility a){
                    unit(u, a);
                    break;
                }
            }
        }
    }

    static void unit(Unit u, ForceFieldAbility a){
        float scale = 1f;
        try{
            if(radiusScale != null) scale = radiusScale.getFloat(a);
        }catch(Throwable ignored){
        }
        float radius = a.radius * scale;
        boolean near = near(u.x, u.y, a.radius + 40f);
        Shield s = units.get(u.id);
        if(!near && s == null) return;
        if(s == null || s.owner != u){
            s = new Shield();
            s.owner = u;
            s.seed = u.id * 31 + 11;
            units.put(u.id, s);
        }
        boolean fresh = s.frame < frame - 1;
        s.frame = frame;
        boolean up = u.shield > 0f && radius > 4f;
        boolean fogged = u.inFogTo(Vars.player.team());
        //разбит: щит только что был и ушёл в ноль
        if(!fresh && s.up && u.shield <= 0f && near && !fogged) shatter(s);
        s.up = up;
        s.x = u.x;
        s.y = u.y;
        s.r = Math.max(radius, 4f);
        s.sides = Math.max(3, a.sides);
        s.rot = a.rotation;
        s.hit = Math.max(0f, s.hit - dt / 180f);
        //перегрузку показываем только под огнём: только что вышедший с завода юнит щит ещё набирает
        s.heat = a.max > 0f ? Mathf.clamp(1f - u.shield / a.max) * s.hit : 0f;
        s.color.set(u.team.color);
        if(up && near && !fogged) visible.add(s);
    }

    static boolean near(float x, float y, float r){
        return x + r >= view.x && y + r >= view.y && x - r <= view.x + view.width && y - r <= view.y + view.height;
    }

    /** Расстояние от центра в долях границы многоугольника: 1 — ровно на куполе. */
    static float norm(Shield s, float x, float y){
        float ax = x - s.x, ay = y - s.y;
        float len = Mathf.len(ax, ay);
        return len < 0.001f ? 0f : len / edge(s, Mathf.atan2(ax, ay) * Mathf.radDeg);
    }

    /** Расстояние от центра до стороны купола в направлении angle (градусы). Вершины — как у Fill.poly: rot + i·360/n. */
    static float edge(Shield s, float angle){
        float sector = 360f / s.sides;
        float a = Mathf.mod(angle - s.rot, sector) - sector / 2f;
        return s.r * Mathf.cosDeg(sector / 2f) / Mathf.cosDeg(a);
    }

    // ---------- попадания ----------

    static void hits(){
        if(visible.isEmpty()) return;
        for(Drawc d : Groups.draw){
            if(!(d instanceof EffectState e) || e.time > 10f || !absorbEffects.contains(e.effect)) continue;
            if(!seen.add(e.id)) continue;
            Shield best = null;
            float bestDiff = 0.3f;
            for(int i = 0; i < visible.size; i++){
                Shield s = visible.get(i);
                float n = norm(s, e.x, e.y);
                //пуля поглощается на куполе или чуть внутри него (быстрые — глубже), снаружи дальше 1.3 — не наша
                float diff = n > 1f ? n - 1f : (1f - n) * 0.45f;
                if(diff < bestDiff){
                    bestDiff = diff;
                    best = s;
                }
            }
            if(best == null) continue;
            best.hit = 1f;
            //очередь в одну точку — один круг: иначе они складываются в слепящее пятно и «жидкое» искажение
            if(crowded(best, e.x - best.x, e.y - best.y)) continue;
            if(ripples.size >= maxRipples) ripples.remove(0);
            Ripple r = new Ripple();
            r.s = best;
            r.ox = e.x - best.x;
            r.oy = e.y - best.y;
            r.maxR = Mathf.clamp(best.r * 0.55f, 14f, 56f) * Mathf.random(0.8f, 1.15f);
            ripples.add(r);
        }
    }

    static boolean crowded(Shield s, float ox, float oy){
        for(int i = ripples.size - 1; i >= 0; i--){
            Ripple p = ripples.get(i);
            if(p.s == s && p.age < 11f && Mathf.within(ox, oy, p.ox, p.oy, 14f)) return true;
        }
        return false;
    }

    /** Круги от удара: две дуги, обрезанные краем купола, и яркая точка в месте попадания. */
    static void drawRipples(){
        Draw.blend(Blending.additive);
        for(int i = ripples.size - 1; i >= 0; i--){
            Ripple p = ripples.get(i);
            p.age += dt;
            Shield s = p.s;
            if(p.age >= rippleLife || !s.up || s.frame != frame){
                if(p.age >= rippleLife || !s.up) ripples.remove(i);
                continue;
            }
            float x = s.x + p.ox, y = s.y + p.oy;
            float t = p.age / rippleLife;
            tmp.set(s.color).lerp(white, 0.35f);
            for(int k = 0; k < 2; k++){
                float tk = (p.age - k * 7f) / (rippleLife - k * 7f);
                if(tk <= 0f || tk >= 1f) continue;
                float q = 1f - tk;
                float rad = 2f + p.maxR * (1f - q * q);
                Draw.color(tmp.r, tmp.g, tmp.b, Math.min(1f, q * (k == 0 ? 0.8f : 0.45f) * amount));
                Lines.stroke(0.5f + 2.2f * q * (k == 0 ? 1f : 0.6f));
                arc(s, x, y, rad);
            }
            if(t < 0.4f){
                float q = 1f - t / 0.4f;
                Draw.color(tmp.r, tmp.g, tmp.b, Math.min(1f, q * 0.5f * amount));
                Draw.rect(Puffs.soft(), x, y, 7f + 7f * (1f - q), 7f + 7f * (1f - q));
            }
        }
        Draw.blend();
    }

    static void arc(Shield s, float cx, float cy, float rad){
        int n = Mathf.clamp((int)(rad * 0.9f), 14, 48);
        float px = cx + rad, py = cy;
        boolean in = norm(s, px, py) <= 1.01f;
        for(int i = 1; i <= n; i++){
            float a = i * 360f / n;
            float x = cx + Mathf.cosDeg(a) * rad, y = cy + Mathf.sinDeg(a) * rad;
            boolean next = norm(s, x, y) <= 1.01f;
            if(in && next) Lines.line(px, py, x, y, false);
            px = x;
            py = y;
            in = next;
        }
    }

    // ---------- перегрузка ----------

    static void overload(Shield s){
        if(s.heat <= 0.3f) return;
        float k = Mathf.clamp((s.heat - 0.3f) / 0.7f);
        float flicker = 0.75f + 0.25f * Mathf.sin(Time.time + s.seed, 2.2f + 3f * (1f - k), 1f)
            * Mathf.sin(Time.time * 1.7f + s.seed, 5f, 1f);
        tmp.set(s.color).lerp(hot, Mathf.clamp(k * 1.5f));
        Draw.blend(Blending.additive);
        //кромка накаляется: широкая тусклая и узкая яркая
        Draw.color(tmp.r, tmp.g, tmp.b, Math.min(1f, k * 0.28f * flicker * amount));
        Lines.stroke(3f + 5f * k);
        Lines.poly(s.x, s.y, s.sides, s.r - 2f - 2f * k, s.rot);
        Draw.color(tmp.r, tmp.g, tmp.b, Math.min(1f, k * 0.9f * flicker * amount));
        Lines.stroke(1.2f + 1.3f * k);
        Lines.poly(s.x, s.y, s.sides, s.r, s.rot);
        if(k > 0.45f){
            float q = (k - 0.45f) / 0.55f;
            Draw.color(hot.r, hot.g, hot.b, Math.min(1f, q * 0.1f * (0.6f + 0.4f * flicker) * amount));
            Fill.poly(s.x, s.y, s.sides, s.r, s.rot);
            cracks(s, q, flicker);
        }
        Draw.blend();

        if(k > 0.3f && dt > 0f && Mathf.random() < dt * k * k * 0.25f * amount * s.r / 100f){
            float a = Mathf.random(360f), e = edge(s, a);
            Puffs.spark(s.x + Mathf.cosDeg(a) * e, s.y + Mathf.sinDeg(a) * e, a + Mathf.range(50f), Mathf.random(0.8f, 2f), Mathf.random(14f, 28f));
        }
    }

    /** Трещины от края внутрь: место и изгибы — по номеру щита, поэтому стоят на месте и только растут. */
    static void cracks(Shield s, float q, float flicker){
        int count = 2 + (int)(q * 9f);
        tmp2.set(hot).lerp(white, 0.45f);
        for(int i = 0; i < count; i++){
            int seed = s.seed * 17 + i * 101;
            float a = Mathf.randomSeed(seed, 0f, 360f), e = edge(s, a);
            float x = s.x + Mathf.cosDeg(a) * e, y = s.y + Mathf.sinDeg(a) * e;
            float dir = a + 180f;
            float step = s.r * 0.085f;
            int segs = 2 + (int)(q * 3f + Mathf.randomSeed(seed + 1, 0f, 1.5f));
            for(int j = 0; j < segs; j++){
                float da = dir + Mathf.randomSeedRange(seed + 7 + j, 55f);
                float len = step * Mathf.randomSeed(seed + 31 + j, 0.6f, 1.4f);
                float nx = x + Mathf.cosDeg(da) * len, ny = y + Mathf.sinDeg(da) * len;
                float fade = 1f - (float)j / segs;
                Draw.color(tmp2.r, tmp2.g, tmp2.b, Math.min(1f, (0.35f + 0.55f * q) * fade * flicker * amount));
                Lines.stroke(0.5f + 1.1f * fade * q);
                Lines.line(x, y, nx, ny);
                x = nx;
                y = ny;
            }
        }
    }

    // ---------- пробой ----------

    static void shatter(Shield s){
        if(breaks.size >= 8) breaks.remove(0);
        Break b = new Break();
        b.x = s.x;
        b.y = s.y;
        b.r = s.r;
        b.color.set(s.color);
        breaks.add(b);
        if(amount <= 0f) return;

        Color c = tmp.set(s.color);
        int n = (int)(Mathf.clamp(s.r * s.r / 90f, 30f, 150f) * Math.min(amount, 2f));
        for(int i = 0; i < n; i++){
            float a = Mathf.random(360f);
            //по площади равномерно, с перевесом к кромке: купол — это оболочка
            float f = Mathf.sqrt(Mathf.random(0.08f, 1f));
            float e = edge(s, a) * f;
            Shard h = shards[shardHead];
            shardHead = (shardHead + 1) % maxShards;
            h.active = true;
            h.x = s.x + Mathf.cosDeg(a) * e;
            h.y = s.y + Mathf.sinDeg(a) * e;
            float dir = a + Mathf.range(28f);
            float speed = Mathf.random(0.35f, 1.5f) * (0.5f + f) * Mathf.clamp(s.r / 90f, 0.6f, 1.6f);
            h.vx = Mathf.cosDeg(dir) * speed;
            h.vy = Mathf.sinDeg(dir) * speed;
            h.rot = Mathf.random(360f);
            h.spin = Mathf.range(9f);
            h.size = Mathf.random(2.2f, 6.5f) * Mathf.clamp(s.r / 90f, 0.65f, 1.4f);
            h.life = 0f;
            h.lifetime = Mathf.random(38f, 85f);
            float w = Mathf.random(0f, 0.45f);
            h.r = Mathf.lerp(c.r, 1f, w);
            h.g = Mathf.lerp(c.g, 1f, w);
            h.b = Mathf.lerp(c.b, 1f, w);
        }
    }

    static void drawShards(){
        for(Shard h : shards){
            if(!h.active) continue;
            h.life += dt;
            if(h.life >= h.lifetime){
                h.active = false;
                continue;
            }
            float damp = Math.max(0f, 1f - 0.035f * dt);
            h.x += h.vx * dt;
            h.y += h.vy * dt;
            h.vx *= damp;
            h.vy *= damp;
            h.rot += h.spin * dt;
            if(!view.contains(h.x, h.y)) continue;

            float fout = 1f - h.life / h.lifetime;
            //«стекло»: кувыркаясь, осколок то почти гаснет, то вспыхивает белым
            float turn = Mathf.sinDeg(h.rot * 2.3f);
            float glint = Mathf.clamp((turn - 0.75f) * 4f);
            float size = h.size * (0.5f + 0.5f * fout);
            float x1 = h.x + Mathf.cosDeg(h.rot) * size, y1 = h.y + Mathf.sinDeg(h.rot) * size;
            float x2 = h.x + Mathf.cosDeg(h.rot + 140f) * size * 0.8f, y2 = h.y + Mathf.sinDeg(h.rot + 140f) * size * 0.8f;
            float x3 = h.x + Mathf.cosDeg(h.rot + 235f) * size * 0.55f, y3 = h.y + Mathf.sinDeg(h.rot + 235f) * size * 0.55f;
            float r = Mathf.lerp(h.r, 1f, glint), g = Mathf.lerp(h.g, 1f, glint), b = Mathf.lerp(h.b, 1f, glint);
            float a = Mathf.clamp(fout * 2f);
            Draw.color(r, g, b, a * (0.28f + 0.2f * Math.abs(turn) + 0.45f * glint));
            Fill.tri(x1, y1, x2, y2, x3, y3);
            Draw.color(r, g, b, a * 0.85f);
            Lines.stroke(0.6f);
            Lines.line(x1, y1, x2, y2);
        }
    }

    /** Вспышка и расходящееся кольцо в момент пробоя; волна гнёт картинку (как у взрывов). */
    static void drawBreaks(){
        for(int i = breaks.size - 1; i >= 0; i--){
            Break b = breaks.get(i);
            b.age += dt;
            float t = b.age / 36f;
            if(t >= 1f){
                breaks.remove(i);
                continue;
            }
            float q = 1f - t;
            float r = b.r * (0.75f + 0.75f * (1f - q * q));
            if(refract > 0f) Blasts.addWave(b.x, b.y, r, 7f * q * Math.min(refract, 1.5f), 10f + b.r * 0.12f);
            if(amount > 0f && b.age < 12f){
                float f = 1f - b.age / 12f;
                Draw.z(zFx);
                Draw.blend(Blending.additive);
                tmp.set(b.color).lerp(white, 0.5f);
                Draw.color(tmp.r, tmp.g, tmp.b, Math.min(1f, 0.55f * f * amount));
                Draw.rect(Puffs.soft(), b.x, b.y, b.r * 2.3f, b.r * 2.3f);
                Draw.blend();
            }
        }
    }

    /** Вспышки пробоя для слоя света: его список очищается позже нашей отрисовки, поэтому он забирает их сам. */
    static void lights(){
        if(amount <= 0f) return;
        for(int i = 0; i < breaks.size; i++){
            Break b = breaks.get(i);
            if(b.age < 12f) Lights.addFlash(b.x, b.y, Math.min(180f, b.r * 1.4f), 1f - b.age / 12f, b.color);
        }
    }

    // ---------- преломление ----------

    static void lenses(){
        //куполов больше, чем влезает в шейдер, — берём крупные
        if(visible.size > maxLens) visible.sort(s -> -s.r);
        for(int i = 0; i < visible.size && lensCount < maxLens; i++){
            Shield s = visible.get(i);
            int n = lensCount++;
            lx[n] = s.x;
            ly[n] = s.y;
            lr[n] = s.r;
            //маленький щит юнита гнёт слабее: иначе сам юнит под ним «плывёт»
            lk[n] = Math.min(refract, 2f) * (s.owner instanceof Unit ? 0.65f : 1f);
            lrot[n] = s.rot * Mathf.degRad;
            lsides[n] = s.sides;
            lheat[n] = s.heat;
            lcr[n] = s.color.r;
            lcg[n] = s.color.g;
            lcb[n] = s.color.b;
        }
        for(int i = ripples.size - 1; i >= 0 && distortCount < maxDistort; i--){
            Ripple p = ripples.get(i);
            if(p.s.frame != frame || !p.s.up) continue;
            float t = p.age / rippleLife;
            if(t >= 0.8f) continue;
            float q = 1f - t;
            int n = distortCount++;
            dx[n] = p.s.x + p.ox;
            dy[n] = p.s.y + p.oy;
            dr[n] = 2f + p.maxR * (1f - q * q);
            ds[n] = 1.3f * q * Math.min(refract, 2f);
        }
    }

    static void uniforms(Shader s){
        float cw = Math.max(Core.camera.width, 1f), ch = Math.max(Core.camera.height, 1f);
        float left = Core.camera.position.x - cw / 2f, bottom = Core.camera.position.y - ch / 2f;
        s.setUniformi("u_shN", lensCount);
        s.setUniformi("u_ripN", distortCount);
        for(int i = 0; i < lensCount; i++){
            s.setUniformf(lensNames[i], (lx[i] - left) / cw, (ly[i] - bottom) / ch, lr[i] / ch, lk[i]);
            s.setUniformf(paramNames[i], lrot[i], lsides[i], lheat[i], 0f);
            s.setUniformf(colorNames[i], lcr[i], lcg[i], lcb[i]);
        }
        for(int i = 0; i < distortCount; i++){
            s.setUniformf(ripNames[i], (dx[i] - left) / cw, (dy[i] - bottom) / ch, dr[i] / ch, ds[i] / ch);
        }
        s.setUniformf("u_ripW", 4.5f / ch);
        //блики кладутся после освещения: без поправки ночью они светятся яркой сеткой
        float dark = Vars.state.rules.lighting ? Mathf.clamp(Vars.state.rules.ambientLight.a) : 0f;
        s.setUniformf("u_glint", 1f - 0.78f * dark);
        //узор внутри купола привязан к миру; период всех частот в шейдере — 500, чтобы числа оставались малыми
        s.setUniformf("u_world", Mathf.mod(left, 500f), Mathf.mod(bottom, 500f), cw, ch);
        s.setUniformf("u_time", (Time.time / 60f) % 628.318f);
    }
}
