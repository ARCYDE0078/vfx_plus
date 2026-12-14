package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Interp;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.graphics.Layer;

/**
 * Частицы производства: крошка, пыль, искры, капли, круги, клубы, трещины, плавающие пылинки.
 * Своё кольцо: сотня буров иначе за секунду прокрутила бы общие кольца Puffs и Sky и стёрла чужие частицы.
 */
final class Grit{
    static final int cap = 2400;

    static final int CHIP = 0, DUST = 1, SPARK = 2, MOLTEN = 3, RING = 4, GLOW = 5, SMOKE = 6, CRACK = 7, SPRAY = 8, MOTE = 9;

    /** Трещины — на земле, под постройками. */
    static final float zGround = Layer.blockUnder + 0.2f;
    static final float zDust = Layer.blockOver + 0.45f;
    static final float zChip = Layer.blockOver + 0.65f;
    static final float zSmoke = Layer.groundUnit + 1.5f;
    /** Внутри окна, которое PostFx копирует в буфер свечения: искры и расплав получают ореол. */
    static final float zGlow = Layer.bullet + 0.45f;
    /**
     * Всё из атласа кладётся на волосок выше мягких пятен: пакет сортируется по глубине,
     * а чередование двух текстур на одной глубине — это лишний вызов отрисовки на каждую частицу.
     */
    static final float over = 0.02f;

    static final float gravity = 0.09f;

    static final class Grain{
        boolean active;
        int kind;
        float x, y, z, vx, vy, vz, drag, life, lifetime, r0, r1, rot, spin, layer;
        float r, g, b, a;
        long seed;
    }

    static final Grain[] ring = new Grain[cap];
    static int head, alive;
    static final Rand rand = new Rand(), shape = new Rand();
    static final Rect view = new Rect();

    private Grit(){}

    static void init(){
        for(int i = 0; i < cap; i++) ring[i] = new Grain();
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] grit", t);
                clear();
            }
        });
    }

    static void clear(){
        for(Grain p : ring){
            if(p != null) p.active = false;
        }
        alive = 0;
    }

    static Grain obtain(int kind, float x, float y, float lifetime, float layer){
        Grain p = ring[head];
        head = (head + 1) % cap;
        if(!p.active) alive++;
        p.active = true;
        p.kind = kind;
        p.x = x;
        p.y = y;
        p.z = p.vx = p.vy = p.vz = 0f;
        p.drag = 0.03f;
        p.life = 0f;
        p.lifetime = lifetime;
        p.layer = layer;
        p.rot = rand.random(360f);
        p.spin = 0f;
        p.r0 = p.r1 = 1f;
        p.r = p.g = p.b = p.a = 1f;
        p.seed = rand.nextLong();
        return p;
    }

    static Grain color(Grain p, float r, float g, float b, float a){
        p.r = Math.min(r, 1f);
        p.g = Math.min(g, 1f);
        p.b = Math.min(b, 1f);
        p.a = a;
        return p;
    }

    static Grain velocity(Grain p, float angle, float speed){
        p.vx = Mathf.cosDeg(angle) * speed;
        p.vy = Mathf.sinDeg(angle) * speed;
        return p;
    }

    /** Кусочек руды или породы: летит по дуге, подпрыгивает, немного лежит и тает. */
    static Grain chip(float x, float y, float angle, float speed, float vz, float size, Color c, float shade){
        Grain p = velocity(obtain(CHIP, x, y, rand.random(70f, 130f), zChip), angle, speed);
        p.z = 1f;
        p.vz = vz;
        p.drag = 0.012f;
        p.r0 = size;
        p.spin = rand.range(14f);
        return color(p, c.r * shade, c.g * shade, c.b * shade, 1f);
    }

    static Grain dust(float x, float y, float angle, float speed, float r0, float r1, float lifetime, float r, float g, float b, float a){
        Grain p = velocity(obtain(DUST, x, y, lifetime, zDust), angle, speed);
        p.drag = 0.055f;
        p.r0 = r0;
        p.r1 = r1;
        return color(p, r, g, b, a);
    }

    static Grain spark(float x, float y, float angle, float speed, float lifetime, float len, float r, float g, float b){
        Grain p = velocity(obtain(SPARK, x, y, lifetime, zGlow), angle, speed);
        p.drag = 0.07f;
        p.r0 = len;
        return color(p, r, g, b, 1f);
    }

    /** Капля расплава: дуга, остывает из жёлтого в красное, на земле чуть тлеет. */
    static Grain molten(float x, float y, float angle, float speed, float vz, float size, float lifetime){
        Grain p = velocity(obtain(MOLTEN, x, y, lifetime, zGlow), angle, speed);
        p.z = 1f;
        p.vz = vz;
        p.drag = 0.008f;
        p.r0 = size;
        return p;
    }

    static Grain ripple(float x, float y, float r0, float r1, float stroke, float lifetime, float layer, float r, float g, float b, float a){
        Grain p = obtain(RING, x, y, lifetime, layer);
        p.r0 = r0;
        p.r1 = r1;
        p.spin = 0f;
        p.z = stroke;
        return color(p, r, g, b, a);
    }

    static Grain glow(float x, float y, float r0, float r1, float lifetime, float r, float g, float b, float a){
        Grain p = obtain(GLOW, x, y, lifetime, zGlow);
        p.r0 = r0;
        p.r1 = r1;
        return color(p, r, g, b, a);
    }

    /** Клуб дыма или пара: vz — подъём (рисуется сдвигом вверх по экрану). */
    static Grain smoke(float x, float y, float r0, float r1, float vz, float lifetime, float grey, float a){
        Grain p = obtain(SMOKE, x, y, lifetime, zSmoke);
        p.r0 = r0;
        p.r1 = r1;
        p.vz = vz;
        p.vx = rand.range(0.04f);
        p.vy = rand.range(0.04f);
        p.drag = 0.01f;
        p.spin = rand.range(0.5f);
        return color(p, grey, grey * 0.98f, grey * 0.96f, a);
    }

    /** Трещина в земле от удара: цвет — цвет жара в первые мгновения. */
    static Grain crack(float x, float y, float angle, float length, float lifetime, float r, float g, float b){
        Grain p = obtain(CRACK, x, y, lifetime, zGround);
        p.rot = angle;
        p.r1 = length;
        return color(p, r, g, b, 1f);
    }

    static Grain spray(float x, float y, float angle, float speed, float vz, float size, float r, float g, float b){
        Grain p = velocity(obtain(SPRAY, x, y, 60f, zChip), angle, speed);
        p.z = 1f;
        p.vz = vz;
        p.drag = 0.01f;
        p.r0 = size;
        return color(p, r, g, b, 0.85f);
    }

    /** Спора, изотопная искорка: медленно всплывает, покачиваясь, и слабо светится. */
    static Grain mote(float x, float y, float vz, float lifetime, float size, float r, float g, float b){
        Grain p = obtain(MOTE, x, y, lifetime, zSmoke);
        p.vz = vz;
        p.r0 = size;
        return color(p, r, g, b, 1f);
    }

    static void update(Grain p, float dt){
        float drag = Math.max(0f, 1f - p.drag * dt);
        p.vx *= drag;
        p.vy *= drag;
        p.x += p.vx * dt;
        p.y += p.vy * dt;
        p.rot += p.spin * dt;
        if(p.kind == CHIP || p.kind == MOLTEN || p.kind == SPRAY){
            if(p.z > 0f || p.vz > 0f){
                p.vz -= gravity * dt;
                p.z += p.vz * dt;
                if(p.z <= 0f){
                    p.z = 0f;
                    if(p.kind == SPRAY){
                        p.life = p.lifetime;
                    }else if(p.kind == CHIP && p.vz < -0.55f){
                        p.vz = -p.vz * 0.35f;
                        p.vx *= 0.55f;
                        p.vy *= 0.55f;
                        p.spin *= 0.5f;
                    }else{
                        p.vx = p.vy = p.vz = p.spin = 0f;
                    }
                }
            }
        }else if(p.kind == SMOKE){
            p.z += p.vz * dt;
            p.vz *= Math.max(0f, 1f - 0.008f * dt);
            float w = Math.min(1f, p.life / 30f);
            p.x += Atmos.windX * w * dt;
            p.y += Atmos.windY * w * dt;
        }else if(p.kind == MOTE){
            p.z += p.vz * dt;
            float w = Math.min(1f, p.life / 30f);
            p.x += (Mathf.sin(p.life / 14f + p.rot) * 0.07f + Atmos.windX * 0.5f * w) * dt;
            p.y += Atmos.windY * 0.5f * w * dt;
        }else if(p.kind == DUST){
            float w = Math.min(1f, p.life / 30f);
            p.x += Atmos.windX * w * dt;
            p.y += Atmos.windY * w * dt;
        }
        p.life += dt;
        if(p.life >= p.lifetime){
            p.active = false;
            alive--;
        }
    }

    static void draw(){
        if(alive <= 0 || Vars.state.isMenu()) return;
        float dt = Vars.state.isPaused() ? 0f : Time.delta;
        boolean show = FxSettings.on();
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(48f);
        TextureRegion soft = Puffs.soft();

        for(int i = 0; i < cap; i++){
            Grain p = ring[i];
            if(!p.active) continue;
            if(dt > 0f) update(p, dt);
            if(!p.active || !show || !view.contains(p.x, p.y)) continue;
            draw(p, soft);
        }

        Draw.reset();
        Draw.z(z);
    }

    static void draw(Grain p, TextureRegion soft){
        float fin = Mathf.clamp(p.life / p.lifetime), fout = 1f - fin;
        boolean spot = p.kind == DUST || p.kind == GLOW || p.kind == SMOKE || p.kind == MOLTEN || p.kind == MOTE;
        Draw.z(spot ? p.layer : p.layer + over);
        switch(p.kind){
            case CHIP -> {
                float alpha = Mathf.clamp(fout * 3.5f);
                if(p.z > 0.4f){
                    Draw.color(0f, 0f, 0f, 0.28f * alpha);
                    Fill.square(p.x, p.y, p.r0 * 0.85f, p.rot);
                }
                float y = p.y + p.z * 0.7f;
                //тёмный обод отделяет кусочек от пола и от самого бура
                Draw.color(p.r * 0.4f, p.g * 0.4f, p.b * 0.4f, alpha * 0.75f);
                Fill.square(p.x, y, p.r0 + 0.2f, p.rot);
                Draw.color(p.r, p.g, p.b, alpha);
                Fill.square(p.x, y, p.r0, p.rot);
                Draw.color(Mathf.lerp(p.r, 1f, 0.45f), Mathf.lerp(p.g, 1f, 0.45f), Mathf.lerp(p.b, 1f, 0.45f), alpha);
                Fill.square(p.x - p.r0 * 0.3f, y + p.r0 * 0.3f, p.r0 * 0.45f, p.rot);
            }
            case DUST -> {
                float rad = Mathf.lerp(p.r0, p.r1, Interp.pow2Out.apply(fin));
                float alpha = p.a * Mathf.clamp(fin * 7f) * fout * fout;
                Draw.color(p.r * 0.5f, p.g * 0.47f, p.b * 0.45f, alpha * 0.6f);
                Draw.rect(soft, p.x + rad * 0.1f, p.y - rad * 0.25f, rad * 2f, rad * 1.8f);
                Draw.color(p.r, p.g, p.b, alpha);
                Draw.rect(soft, p.x, p.y, rad * 2f, rad * 2f);
            }
            case SPARK -> {
                float len = p.r0 * (0.35f + fout) * Math.min(1f, Mathf.len(p.vx, p.vy) + 0.3f);
                Draw.blend(Blending.additive);
                Draw.color(p.r, p.g * (0.55f + 0.45f * fout), p.b * fout, Mathf.clamp(fout * 1.8f));
                Lines.stroke(0.65f);
                Lines.lineAngle(p.x, p.y, Mathf.angle(p.vx, p.vy), len);
                Draw.blend();
            }
            case MOLTEN -> {
                float y = p.y + p.z * 0.7f;
                float g = Mathf.lerp(0.85f, 0.22f, Mathf.clamp(fin * 1.25f));
                float b = Mathf.lerp(0.42f, 0.04f, Mathf.clamp(fin * 2f));
                float alpha = Mathf.clamp(fout * 2.2f);
                boolean landed = p.z <= 0f;
                Draw.blend(Blending.additive);
                Draw.color(1f, g * 0.8f, b, 0.45f * alpha);
                Draw.rect(soft, p.x, y, p.r0 * 6f, p.r0 * (landed ? 4f : 6f));
                Draw.blend();
                Draw.z(p.layer + over);
                Draw.color(1f, g, b, alpha);
                Fill.circle(p.x, y, p.r0 * (landed ? 0.75f : 1f));
            }
            case RING -> {
                float rad = Mathf.lerp(p.r0, p.r1, Interp.pow3Out.apply(fin));
                Draw.color(p.r, p.g, p.b, p.a * fout);
                Lines.stroke(p.z * fout + 0.25f);
                Lines.circle(p.x, p.y, rad);
            }
            case GLOW -> {
                float rad = Mathf.lerp(p.r0, p.r1, Interp.pow2Out.apply(fin));
                Draw.blend(Blending.additive);
                Draw.color(p.r, p.g, p.b, p.a * fout * fout);
                Draw.rect(soft, p.x, p.y, rad * 2f, rad * 2f);
                Draw.blend();
            }
            case SMOKE -> {
                float rad = Mathf.lerp(p.r0, p.r1, Interp.pow2Out.apply(fin));
                float alpha = p.a * Mathf.clamp(fin * 6f) * fout;
                Draw.color(p.r, p.g, p.b, alpha);
                Draw.rect(soft, p.x, p.y + p.z, rad * 2f, rad * 2f, p.rot);
            }
            case SPRAY -> {
                Draw.color(p.r, p.g, p.b, p.a * Mathf.clamp(fout * 2f));
                Fill.circle(p.x, p.y + p.z * 0.7f, p.r0);
            }
            case MOTE -> {
                float alpha = Mathf.clamp(fin * 6f) * Mathf.clamp(fout * 2f);
                float y = p.y + p.z * 0.7f;
                Draw.blend(Blending.additive);
                Draw.color(p.r, p.g, p.b, 0.4f * alpha);
                Draw.rect(soft, p.x, y, p.r0 * 7f, p.r0 * 7f);
                Draw.blend();
                Draw.z(p.layer + over);
                Draw.color(Mathf.lerp(p.r, 1f, 0.3f), Mathf.lerp(p.g, 1f, 0.3f), Mathf.lerp(p.b, 1f, 0.3f), alpha);
                Fill.circle(p.x, y, p.r0);
            }
            case CRACK -> crack(p, fin, fout);
            default -> {}
        }
    }

    /** Ломаная из четырёх колен, растёт за несколько тиков; сперва раскалена, потом темнеет и затягивается. */
    static void crack(Grain p, float fin, float fout){
        shape.setSeed(p.seed);
        float grow = Mathf.clamp(p.life / 7f);
        float heat = Mathf.clamp(1f - p.life / 45f);
        float alpha = Mathf.clamp(fout * 2.5f);
        float x = p.x, y = p.y, ang = p.rot;
        float seg = p.r1 / 4f;
        for(int i = 0; i < 4; i++){
            float part = Mathf.clamp(grow * 4f - i);
            float turn = shape.range(38f);
            if(part <= 0f) break;
            ang = p.rot + turn;
            float nx = x + Mathf.cosDeg(ang) * seg * part, ny = y + Mathf.sinDeg(ang) * seg * part;
            float stroke = 1.1f * (1f - i * 0.2f);
            Draw.color(0.07f, 0.06f, 0.05f, 0.45f * alpha);
            Lines.stroke(stroke);
            Lines.line(x, y, nx, ny);
            if(heat > 0f){
                Draw.blend(Blending.additive);
                Draw.color(p.r, p.g, p.b, heat * 0.85f);
                Lines.stroke(stroke * 0.55f);
                Lines.line(x, y, nx, ny);
                Draw.blend();
            }
            x = nx;
            y = ny;
        }
    }
}
