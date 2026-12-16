package shadersmod;

import arc.Core;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Interp;
import arc.math.Mathf;
import arc.math.Rand;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Liquids;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.world.Tile;
import mindustry.world.blocks.environment.Floor;

/**
 * Крушение капсулы посадочной площадки. Прогноз посадки не сбылся (замерли вода или разгрузка, площадку выключили) —
 * капсула подлёта не виснет и не тает в воздухе: теряет тягу, кувыркаясь падает рядом с площадкой и сгорает —
 * лежит в огне и чернеет, разваливается на обугленные куски (Shards), оставляет гарь. В жидкости (кроме шлака) —
 * всплеск, пар и тонет. Только картинка: ни урона, ни пожара, ни ресурсов; настоящая капсула прилетит, когда площадка
 * действительно будет готова.
 * Вызывает только LaunchFx (crash / draw / clear), свет забирает Lights.
 */
final class Wrecks{
    /** До развала корпуса; догорание после него; гарь всего и её таяние; затопление (тики). */
    static final float burnLife = 260f, dieTime = 160f, scorchLife = 1500f, scorchFade = 450f, sinkLife = 110f;
    static final int max = 24, flames = 6, frames = 40;
    /** Кадр ванильного огня в тиках (FireComp: 90 тиков на 40 кадров). */
    static final float frameTime = 2.25f;

    static final class Wreck{
        TextureRegion region;
        float w, hh, sc;
        /** Падение: начало, начальный наклон пути (скорость × длительность), точка удара, длительность. */
        float x0, y0, h0, mx, my, mh, tx, ty, fall;
        float gx, gy, h, rot, spin, a0, trail;
        /** Тики с отмены и после удара. */
        float t, after;
        boolean down, wet, broke, liquid;
        Floor floor;
        final Color dust = new Color(0.55f, 0.5f, 0.45f, 1f);
        /** Языки пламени: место и поперечник в долях ширины корпуса, сдвиг кадра. */
        final float[] fx = new float[flames], fy = new float[flames], fk = new float[flames], fp = new float[flames];
    }

    static final Seq<Wreck> wrecks = new Seq<>();
    static final Rand rand = new Rand();
    static final Color color = new Color(), flashC = new Color(1f, 0.55f, 0.22f, 1f);
    static TextureRegion[] fire;
    static float clock;

    private Wrecks(){}

    static void clear(){
        wrecks.clear();
    }

    // ---------- отмена подлёта ----------

    /** Капсула подлёта p брошена: дальше она падает и горит сама по себе (площадка может сажать следующую). */
    static void crash(LaunchFx.Pod p){
        if(wrecks.size >= max) wrecks.remove(0);
        Wreck w = new Wreck();
        w.region = p.region;
        w.w = p.w;
        w.hh = p.hh;
        w.sc = Math.max(p.sc, 0.2f);
        w.gx = w.x0 = p.gx;
        w.gy = w.y0 = p.gy;
        w.h = w.h0 = p.h;
        w.rot = p.rot;
        w.spin = rand.random(4f, 7f) * (rand.chance(0.5f) ? 1f : -1f);
        //какой была видна (только что появившаяся — ещё прозрачная), такой и начинает падать
        w.a0 = Interp.smooth.apply(Mathf.clamp(p.fin / 0.12f)) * Interp.smooth.apply(Mathf.clamp(p.age / 20f));
        pick(p, w);

        float dist = Mathf.len(w.tx - w.x0, w.ty - w.y0);
        w.fall = Mathf.clamp((dist + p.h) / (2.1f * w.sc), 55f, 115f);
        //сначала летит, как летела (к площадке и вниз), но не резвее, чем позволяет плавная кривая
        float along = p.v * Mathf.cosDeg(p.gamma) * w.fall;
        w.mx = -p.hx * along;
        w.my = -p.hy * along;
        float m = Mathf.len(w.mx, w.my), lim = 1.8f * dist;
        if(m > lim && m > 0.001f){
            w.mx *= lim / m;
            w.my *= lim / m;
        }
        w.mh = -Mathf.clamp(p.v * Mathf.sinDeg(p.gamma) * w.fall, 0f, 2f * p.h);

        //по краям корпуса и маленький в середине: капсула под огнём должна читаться
        for(int i = 0; i < flames; i++){
            float a = i * 360f / (flames - 1) + rand.range(25f), d = i == 0 ? 0f : rand.random(0.3f, 0.44f);
            w.fx[i] = Mathf.cosDeg(a) * d;
            w.fy[i] = Mathf.sinDeg(a) * d;
            w.fk[i] = i == 0 ? 0.34f : rand.random(0.36f, 0.54f);
            w.fp[i] = rand.random(frames);
        }
        wrecks.add(w);
    }

    /** Место удара: рядом с площадкой, лучше со стороны захода и на свободной земле; не в кучу с другими обломками. */
    static void pick(LaunchFx.Pod p, Wreck w){
        float half = p.padSize / 2f, r = Math.max(w.w, w.hh) / 2f;
        float base = Mathf.angle(p.hx, p.hy);
        float best = Float.MAX_VALUE;
        w.tx = p.x0 + half + r;
        w.ty = p.y0;
        for(int i = 0; i < 24; i++){
            float ang = base + rand.range(i < 10 ? 65f : 180f);
            float d = half + r + rand.random(1f, 18f);
            float x = p.x0 + Mathf.cosDeg(ang) * d, y = p.y0 + Mathf.sinDeg(ang) * d;
            int tx = Mathf.round(x / Vars.tilesize), ty = Mathf.round(y / Vars.tilesize);
            if(Vars.world.tile(tx, ty) == null) continue;
            //в сторону от захода — только если с его стороны занято
            float score = i < 10 ? 0f : 0.5f;
            for(int dx = -1; dx <= 1; dx++){
                for(int dy = -1; dy <= 1; dy++){
                    Tile t = Vars.world.tile(tx + dx, ty + dy);
                    if(t == null) score += 1f;
                    else if(t.block() != Blocks.air) score += t.build != null ? 1f : 0.6f;
                }
            }
            for(int k = 0; k < wrecks.size; k++){
                Wreck o = wrecks.get(k);
                if(!o.broke && Mathf.within(x, y, o.tx, o.ty, r * 1.8f)) score += 4f;
            }
            if(score < best){
                best = score;
                w.tx = x;
                w.ty = y;
                if(score <= 0f) break;
            }
        }
    }

    // ---------- кадр ----------

    static void draw(float dt, float amount){
        if(wrecks.isEmpty()) return;
        clock += dt;
        for(int i = wrecks.size - 1; i >= 0; i--){
            Wreck w = wrecks.get(i);
            if(dt > 0f) update(w, dt, amount);
            if(w.down && w.after > (w.wet ? sinkLife + 30f : scorchLife)){
                wrecks.remove(i);
                continue;
            }
            if(!Shards.visible(w.gx, w.gy, 60f + w.h * 1.6f)) continue;
            if(w.down) drawDown(w);
            else drawFall(w);
        }
    }

    static void update(Wreck w, float dt, float amount){
        if(!w.down){
            w.t += dt;
            float ox = w.gx, oy = w.gy, oh = w.h;
            float u = Mathf.clamp(w.t / w.fall);
            path(w, u);
            //закрутка набирается: тяга пропала — повело, потом кувырком
            w.rot += w.spin * Mathf.clamp(w.t / 30f) * dt;
            if(Shards.visible(w.gx, w.gy, 60f + w.h * 1.6f)) trail(w, ox, oy, oh, dt, amount);
            if(u >= 1f) impact(w, amount);
        }else{
            w.after += dt;
            boolean vis = Shards.visible(w.gx, w.gy, 60f);
            if(w.wet){
                if(vis) steam(w, dt, amount);
            }else{
                if(vis) burn(w, dt, amount);
                if(!w.broke && w.after >= burnLife) breakUp(w, vis, amount);
            }
        }
    }

    /**
     * Падение — кривая Эрмита от места отмены (с тем ходом, что был) до точки удара; высота только убывает и к земле всё
     * быстрее. Брошенную у самой земли подкидывает — иначе она бы просто ехала вбок.
     */
    static void path(Wreck w, float u){
        float u2 = u * u, u3 = u2 * u;
        float a = 2f * u3 - 3f * u2 + 1f, b = u3 - 2f * u2 + u, c = -2f * u3 + 3f * u2, d = u3 - u2;
        w.gx = a * w.x0 + b * w.mx + c * w.tx + d * (w.tx - w.x0) * 0.6f;
        w.gy = a * w.y0 + b * w.my + c * w.ty + d * (w.ty - w.y0) * 0.6f;
        float hop = Math.max(0f, 24f * w.sc - w.h0);
        w.h = Math.max(0f, a * w.h0 + b * w.mh + d * (-2f * w.h0) + hop * 4f * u * (1f - u));
    }

    /** Шлейф подбитой: чёрный дым с пламенем и искрами вдоль пути. */
    static void trail(Wreck w, float ox, float oy, float oh, float dt, float amount){
        float moved = Mathf.len(Mathf.len(w.gx - ox, w.gy - oy), w.h - oh);
        float step = 4.5f / Math.max(0.3f, Math.min(amount, 2f)) * Sky.sparse();
        w.trail += moved;
        int n = 0;
        while(w.trail >= step && n < 6){
            w.trail -= step;
            float f = moved > 0f ? Mathf.clamp(1f - w.trail / moved) : 1f;
            float x = Mathf.lerp(ox, w.gx, f), y = Mathf.lerp(oy, w.gy, f), h = Mathf.lerp(oh, w.h, f);
            //у самой земли дым не кладём: конец пути почти отвесный, клубы легли бы в одну точку чёрным комом поверх корпуса
            float thick = Mathf.clamp((h - 18f) / 30f);
            if(thick > 0.05f){
                Sky.P s = soot(x + rand.range(2f), y + rand.range(2f), h, rand.random(40f, 75f), 1.4f, rand.random(5f, 8f), 0.45f * thick);
                s.lean = 0f;
                s.warm = 0.3f;
                s.vh = rand.random(0.03f, 0.09f);
            }
            Sky.fireEmber(x + rand.range(3f), y + rand.range(3f), h, rand.random(9f, 20f),
                rand.random(3f, 5f), 1.2f, 1f, rand.random(0.45f, 0.65f), 0.15f, 0.8f);
            if(rand.chance(0.35f)) spark(x, y, h, 0.5f);
            n++;
        }
        if(n == 6) w.trail = 0f;
    }

    static Sky.P soot(float x, float y, float h, float life, float r0, float r1, float alpha){
        Sky.P p = Sky.soot(x, y, h, life, r0, r1);
        float g = rand.random(0.13f, 0.21f);
        p.r = g * 1.04f;
        p.g = g;
        p.b = g * 0.98f;
        p.a = alpha;
        p.vx = rand.range(0.08f);
        p.vy = rand.range(0.08f);
        p.drag = 0.012f;
        p.dragH = 0.0045f;
        return p;
    }

    static void spark(float x, float y, float h, float speed){
        Sky.P p = Sky.fireEmber(x + rand.range(3f), y + rand.range(3f), Math.max(h, 2f), rand.random(30f, 65f),
            0.6f, rand.random(1.1f, 1.7f), 1f, rand.random(0.65f, 0.85f), 0.3f, 0.95f);
        p.vx = rand.range(speed);
        p.vy = rand.range(speed);
        p.vh = rand.random(0.1f, speed);
        p.drag = 0.035f;
        p.dragH = 0.02f;
    }

    // ---------- удар ----------

    static void impact(Wreck w, float amount){
        w.down = true;
        w.gx = w.tx;
        w.gy = w.ty;
        w.h = 0f;
        w.after = 0f;
        Tile tile = Vars.world.tileWorld(w.tx, w.ty);
        w.floor = tile == null ? null : tile.floor();
        //на постройке (мост, конвейер над водой) лежит на ней, а не тонет
        w.liquid = w.floor != null && w.floor.isLiquid && tile.build == null;
        w.wet = w.liquid && w.floor.liquidDrop != Liquids.slag;
        if(w.floor != null && !w.floor.isLiquid) Puffs.floorColor(w.floor, w.dust);
        if(!Shards.visible(w.gx, w.gy, 60f)) return;
        float a = Mathf.clamp(amount, 0.3f, 2f), r = w.w / 2f;

        if(w.wet){
            Puffs.liquidColor(w.floor, color);
            for(int i = 0; i < 3; i++) Puffs.ripple(w.gx, w.gy, r * (0.4f + 0.3f * i), r * (1.5f + 0.6f * i), color);
            for(int i = 0; i < 26 * a; i++){
                float ang = rand.random(360f), d = rand.random(r * 0.8f);
                Puffs.drop(w.gx + Mathf.cosDeg(ang) * d, w.gy + Mathf.sinDeg(ang) * d, ang,
                    rand.random(0.3f, 1.2f), rand.random(1.4f, 3f), color);
            }
            for(int i = 0; i < 12 * a; i++) steamPuff(w, 1f);
            return;
        }

        int n = (int)(18 * a);
        for(int i = 0; i < n; i++){
            float ang = i * 360f / n + rand.range(10f);
            Puffs.dust(w.gx + Mathf.cosDeg(ang) * r * 0.6f, w.gy + Mathf.sinDeg(ang) * r * 0.6f, ang, 4, w.dust, 0.9f);
        }
        for(int i = 0; i < 18 * a; i++){
            Puffs.spark(w.gx, w.gy, rand.random(360f), rand.random(1.2f, 4f), rand.random(14f, 30f));
        }
        for(int i = 0; i < 9 * a; i++){
            float ang = rand.random(360f), spd = rand.random(0.3f, 0.9f);
            Sky.P s = soot(w.gx, w.gy, rand.random(2f, 6f), rand.random(100f, 180f), 4f, rand.random(11f, 18f), 0.6f);
            s.vx = Mathf.cosDeg(ang) * spd;
            s.vy = Mathf.sinDeg(ang) * spd;
            s.vh = rand.random(0.1f, 0.35f);
            s.drag = 0.03f;
            s.warm = 1f;
            Sky.fireEmber(w.gx + Mathf.cosDeg(ang) * r * 0.4f, w.gy + Mathf.sinDeg(ang) * r * 0.4f, 4f, rand.random(16f, 30f),
                rand.random(5f, 8f), rand.random(10f, 14f), 1f, rand.random(0.45f, 0.65f), 0.15f, 0.85f);
        }
        for(int i = 0; i < 10 * a; i++) spark(w.gx, w.gy, 3f, 1.1f);
    }

    static void steamPuff(Wreck w, float force){
        float ang = rand.random(360f), d = rand.random(w.w * 0.3f);
        Sky.P s = Sky.smoke(w.gx + Mathf.cosDeg(ang) * d, w.gy + Mathf.sinDeg(ang) * d, rand.random(2f, 5f),
            rand.random(110f, 200f), 3f, rand.random(9f, 16f), rand.random(0.86f, 0.95f), 0.5f * force);
        s.vx = Mathf.cosDeg(ang) * rand.random(0.1f, 0.5f);
        s.vy = Mathf.sinDeg(ang) * rand.random(0.1f, 0.5f);
        s.vh = rand.random(0.1f, 0.35f);
        s.drag = 0.025f;
        s.dragH = 0.006f;
    }

    static void steam(Wreck w, float dt, float amount){
        float left = 1f - w.after / sinkLife;
        if(left <= 0f) return;
        if(rand.chance(Math.min(1f, 0.3f * left * amount * dt))) steamPuff(w, left);
        if(rand.chance(Math.min(1f, 0.12f * dt))){
            Puffs.liquidColor(w.floor, color);
            float r = w.w * 0.3f;
            Puffs.ripple(w.gx + rand.range(r), w.gy + rand.range(r), 2f, rand.random(8f, 15f), color);
        }
    }

    // ---------- горение ----------

    /** Сила огня: занимается за треть секунды, держится до развала, потом догорает. */
    static float heat(Wreck w){
        return Mathf.clamp(w.after / 20f) * Mathf.clamp((burnLife + dieTime - w.after) / dieTime);
    }

    static void burn(Wreck w, float dt, float amount){
        float k = heat(w);
        //после огня корпус ещё немного курится
        float smoke = Math.max(k, 0.3f * Mathf.clamp((burnLife + dieTime + 200f - w.after) / 200f));
        float r = w.w * 0.22f;
        if(smoke > 0f && rand.chance(Math.min(1f, 0.24f * smoke * amount * dt / Sky.sparse()))){
            Sky.P s = soot(w.gx + rand.range(r), w.gy + rand.range(r), 6f, rand.random(150f, 230f),
                3f + 1.5f * k, rand.random(9f, 15f) * (0.6f + 0.4f * k), 0.28f + 0.32f * smoke);
            s.vh = rand.random(0.25f, 0.45f);
            s.warm = 0.8f * k;
        }
        if(rand.chance(Math.min(1f, 0.14f * k * amount * dt))) spark(w.gx + rand.range(r), w.gy + rand.range(r), 4f, 0.45f);
    }

    static void breakUp(Wreck w, boolean vis, float amount){
        w.broke = true;
        if(!vis) return;
        Shards.onWreck(w.region, w.gx, w.gy, w.rot);
        for(int i = 0; i < 12; i++) spark(w.gx + rand.range(w.w * 0.2f), w.gy + rand.range(w.w * 0.2f), 3f, 0.9f);
        for(int i = 0; i < 4 * Math.min(amount, 2f); i++){
            Sky.P s = soot(w.gx + rand.range(6f), w.gy + rand.range(6f), 3f, rand.random(90f, 160f), 4f, rand.random(10f, 16f), 0.5f);
            s.vh = rand.random(0.15f, 0.35f);
        }
    }

    // ---------- отрисовка ----------

    static void drawFall(Wreck w){
        float u = Mathf.clamp(w.t / w.fall);
        float fade = Mathf.lerp(w.a0, 1f, Mathf.clamp(w.t / 14f));
        float alpha = Mathf.clamp((Sky.kMax - Sky.depth(w.h)) * 8f) * fade;
        LaunchFx.podShadow(w.region, w.gx, w.gy, w.h, w.sc, w.w, w.hh, w.rot, fade);
        if(alpha <= 0f) return;

        float s0 = Sky.project(w.gx, w.gy, w.h);
        float x = Sky.px, y = Sky.py;
        float sv = Math.min(1f + (s0 - 1f) * 2.4f, 2.6f);
        boolean night = Vars.state.rules.lighting && Vars.state.rules.ambientLight.a > 0.01f;
        float z = night ? LaunchFx.zPodNight : LaunchFx.zPod;
        float size = w.w * sv;
        float flick = 0.8f + 0.2f * Mathf.sin(clock * 0.9f + w.tx);
        TextureRegion soft = Puffs.soft();
        Reflections.noReflect(x, y, size + 16f, alpha * Mathf.clamp((w.h / w.sc - 4f) / 18f));

        //двигатель чихает и глохнет
        float cough = Mathf.clamp(1f - w.t / 40f);
        Draw.blend(Blending.additive);
        if(cough > 0f && Mathf.sin(w.t * 1.3f) + Mathf.sin(w.t * 0.47f) > 0.2f){
            Draw.z(z - 0.04f);
            Draw.color(1f, 0.83f, 0.47f, 0.8f * cough * alpha);
            Draw.rect(soft, x, y, size * 1.4f, size * 1.4f);
        }
        Draw.z(z - 0.02f);
        float lit = Mathf.clamp(w.t / 12f);
        Draw.color(1f, 0.45f, 0.1f, 0.5f * lit * flick * alpha);
        Draw.rect(soft, x, y, size * 1.6f, size * 1.6f);
        Draw.blend();

        Draw.z(z);
        float shade = 1f - 0.35f * u;
        float dim = night ? 0.6f + 0.4f * lit : 1f;
        Draw.color(shade * dim, shade * 0.93f * dim, shade * 0.88f * dim, alpha);
        Draw.rect(w.region, x, y, w.w * sv, w.hh * sv, w.rot);

        drawFlames(w, x, y, sv, lit * alpha, z + 0.02f, 0.85f);
        if(Vars.state.rules.lighting) Drawf.light(x, y, 70f * sv * flick, flashC, 0.7f * alpha * lit);
        Draw.color();
    }

    static void drawDown(Wreck w){
        float x = w.gx, y = w.gy;
        TextureRegion soft = Puffs.soft();

        if(w.wet){
            //тонет: темнеет под цвет воды, уменьшается и пропадает
            float k = Mathf.clamp(w.after / sinkLife);
            if(k >= 1f) return;
            Puffs.liquidColor(w.floor, color);
            float s = 1f - 0.28f * k, m = 0.75f * Mathf.clamp(k * 1.6f);
            Draw.z(Layer.blockUnder);
            Draw.color(Mathf.lerp(1f, color.r, m), Mathf.lerp(1f, color.g, m), Mathf.lerp(1f, color.b, m), 1f - k * k);
            Draw.rect(w.region, x, y + Mathf.sin(w.after, 7f, 1.2f * (1f - k)), w.w * s, w.hh * s, w.rot + Mathf.sin(w.after, 11f, 4f * (1f - k)));
            Draw.color();
            return;
        }

        float k = heat(w);
        float flick = 0.82f + 0.11f * Mathf.sin(clock * 0.53f + w.tx) + 0.07f * Mathf.sin(clock * 1.31f + w.ty);
        Draw.z(Layer.scorch + 0.6f);
        if(!w.liquid){
            float sa = Mathf.clamp(w.after / 8f) * Mathf.clamp((scorchLife - w.after) / scorchFade);
            Draw.color(0.05f, 0.04f, 0.035f, 0.6f * sa);
            Draw.rect(soft, x, y, w.w * 1.5f, w.w * 1.35f);
            Draw.color(0.05f, 0.04f, 0.035f, 0.45f * sa);
            for(int i = 1; i < flames; i++){
                float d = w.w * w.fk[i];
                Draw.rect(soft, x + w.fx[i] * w.w * 2f, y + w.fy[i] * w.w * 2f, d, d);
            }
        }

        //корпус: чернеет в огне, после развала его сменяют куски (без осколков в настройках — просто тает)
        float gone = w.broke ? Mathf.clamp((w.after - burnLife) / (Shards.amount() > 0f ? 14f : 120f)) : 0f;
        float charred = Mathf.clamp(w.after / (burnLife * 0.85f));
        //от удара приплюснута и тут же отыгрывает
        float squash = 0.14f * Mathf.clamp(1f - w.after / 14f);
        if(gone < 1f){
            Draw.z(Layer.turret + 1f);
            Draw.color(0f, 0f, 0f, 0.35f * (1f - gone));
            Draw.rect(soft, x - 1.5f, y - 2f, w.w * 1.15f, w.w * 1.15f);
            float c = Mathf.lerp(0.66f, 0.22f, charred);
            Draw.z(Layer.turret + 1.1f);
            Draw.color(c, c * 0.93f, c * 0.88f, 1f - gone);
            Draw.rect(w.region, x, y, w.w * (1f + squash), w.hh * (1f - squash), w.rot);
            //раскалённые бока пульсируют
            Draw.blend(Blending.additive);
            Draw.z(Layer.turret + 1.2f);
            Draw.color(1f, 0.34f, 0.06f, 0.45f * k * flick * (1f - gone));
            Draw.rect(w.region, x, y, w.w * (1f + squash), w.hh * (1f - squash), w.rot);
            Draw.blend();
        }

        //вспышка удара
        if(w.after < 18f){
            float f = 1f - w.after / 18f;
            Draw.blend(Blending.additive);
            Draw.z(Layer.effect + 0.04f);
            Draw.color(1f, 0.72f, 0.4f, 0.9f * f * f);
            Draw.rect(soft, x, y, w.w * 3.6f, w.w * 3.6f);
            Draw.color(1f, 0.96f, 0.85f, f);
            Draw.rect(soft, x, y, w.w * 1.6f, w.w * 1.6f);
            Draw.blend();
        }

        if(k > 0.01f){
            Draw.blend(Blending.additive);
            Draw.z(Layer.turret + 1.3f);
            Draw.color(1f, 0.45f, 0.1f, 0.32f * k * flick);
            Draw.rect(soft, x, y, w.w * 2.4f, w.w * 2.4f);
            Draw.blend();
            drawFlames(w, x, y, 1f, Math.min(k, 0.75f), Layer.effect, 0.45f + 0.55f * Mathf.clamp(k * 1.3f));
            if(Vars.state.rules.lighting) Drawf.light(x, y, 90f * flick, flashC, 0.8f * k);
        }
        Draw.color();
    }

    /** Ванильные языки огня на корпусе (крутятся вместе с ним, пока падает). */
    static void drawFlames(Wreck w, float x, float y, float sv, float alpha, float z, float scale){
        if(alpha <= 0.01f) return;
        if(fire == null){
            fire = new TextureRegion[frames];
            for(int i = 0; i < frames; i++) fire[i] = Core.atlas.find("fire" + i);
        }
        float cos = Mathf.cosDeg(w.rot), sin = Mathf.sinDeg(w.rot);
        Draw.z(z);
        for(int i = 0; i < flames; i++){
            TextureRegion r = fire[(int)(clock / frameTime + w.fp[i]) % frames];
            if(!r.found()) return;
            float ox = (w.fx[i] * cos - w.fy[i] * sin) * w.w * sv, oy = (w.fx[i] * sin + w.fy[i] * cos) * w.w * sv;
            float s = w.fk[i] * w.w * scale * sv;
            Draw.color(1f, 1f, 1f, Math.min(1f, alpha * 1.2f));
            Draw.rect(r, x + ox, y + oy + s * 0.2f, s, s * r.height / r.width);
        }
        Draw.color();
    }

    // ---------- свет ----------

    static void lights(){
        for(int i = 0; i < wrecks.size; i++){
            Wreck w = wrecks.get(i);
            if(!w.down || w.wet) continue;
            float hit = Mathf.clamp(1f - w.after / 30f);
            float power = Math.max(hit, 0.5f * heat(w) * (0.85f + 0.15f * Mathf.sin(clock * 0.6f + w.tx)));
            if(power > 0.02f) Lights.addFlash(w.gx, w.gy, 60f + 90f * hit, power, flashC);
        }
    }
}
