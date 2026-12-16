package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.entities.bullet.MassDriverBolt;
import mindustry.gen.Building;
import mindustry.gen.Bullet;
import mindustry.gen.Groups;
import mindustry.graphics.Layer;
import mindustry.world.blocks.distribution.MassDriver;

/**
 * Масс-катапульта: накопление заряда перед выстрелом (кольцо стягивается, искры тянутся к дулу), вспышка и волна
 * на выстреле, светящийся след за снарядом и удар с пылью при приёме.
 *
 * Выстрел и приём различаем по самой постройке: в обоих случаях перезарядка прыгает в 1, но при выстреле ресурсы
 * из неё уходят, а при приёме приходят.
 */
final class DriverFx{
    static final Color glowColor = Color.valueOf("ffd27a"), core = Color.valueOf("fff6de");
    static final float zTop = Layer.bullet + 0.4f;

    static final class Blast{
        float x, y, rot, age, size;
        boolean receive;
    }

    static final Seq<Blast> blasts = new Seq<>();
    static final Color tmp = new Color();

    private DriverFx(){}

    static void clear(){
        blasts.clear();
    }

    static void visit(MassDriver.MassDriverBuild b, Industry.State s, float amount){
        MassDriver block = (MassDriver)b.block;
        boolean fresh = Industry.fresh(s);
        float reload = b.reloadCounter;
        int items = b.items.total();
        float size = block.size / 3f;

        if(!fresh && reload > 0.9f && s.progress < 0.5f){
            float ang = b.rotation;
            if(items < s.items){
                float mx = b.x + Angles.trnsx(ang, block.translation + 4f), my = b.y + Angles.trnsy(ang, block.translation + 4f);
                add(mx, my, ang, size, false);
                int sparks = Industry.count(16f, amount);
                for(int i = 0; i < sparks; i++){
                    Puffs.Puff p = Puffs.spark(mx, my, ang + Mathf.range(24f), Mathf.random(1.6f, 4.6f), Mathf.random(14f, 30f));
                    Puffs.color(p, 1f, Mathf.random(0.75f, 0.95f), Mathf.random(0.4f, 0.65f), 1f);
                }
                //отдача: пыль из-под основания назад и в стороны
                for(int i = 0; i < Industry.count(10f, amount); i++){
                    float a = ang + 180f + Mathf.range(80f);
                    Puffs.dust(b.x + Angles.trnsx(a, 10f), b.y + Angles.trnsy(a, 10f), a, 3, floorColor(b), 0.45f);
                }
            }else if(items > s.items){
                add(b.x, b.y, ang, size, true);
                for(int i = 0; i < Industry.count(22f, amount); i++){
                    float a = Mathf.random(360f);
                    Puffs.dust(b.x + Angles.trnsx(a, Mathf.random(6f, 13f)), b.y + Angles.trnsy(a, Mathf.random(6f, 13f)), a, 4, floorColor(b), 0.55f);
                }
                for(int i = 0; i < Industry.count(10f, amount); i++){
                    Puffs.spark(b.x, b.y, Mathf.random(360f), Mathf.random(1.4f, 3.4f), Mathf.random(12f, 26f));
                }
            }
        }
        s.progress = reload;
        s.items = items;

        charge(b, block, s, amount);
    }

    static Color floorColor(Building b){
        return Puffs.floorColor(b.tile.floor(), tmp);
    }

    /** Заряд: виден, только если выстрел действительно будет (есть цель с местом, груз и питание). */
    static void charge(MassDriver.MassDriverBuild b, MassDriver block, Industry.State s, float amount){
        float target = 0f;
        if(b.link != -1 && b.efficiency > 0f && b.items.total() >= block.minDistribute){
            //то же, что ванильный linkValid() (он закрыт): цель — такая же катапульта своей команды в радиусе
            Building other = mindustry.Vars.world.build(b.link);
            if(other != null && other.block == block && other.team == b.team && b.within(other, block.range)
                && other.block.itemCapacity - other.items.total() >= block.minDistribute){
                target = Mathf.clamp((1f - b.reloadCounter - 0.3f) / 0.7f);
            }
        }
        //выстрел снимает заряд сразу, отмена — плавно
        s.heat = b.reloadCounter > 0.9f ? 0f : Mathf.approach(s.heat, target, Industry.dt / 20f);
        float k = s.heat;
        if(k <= 0.02f) return;

        float ang = b.rotation;
        float mx = b.x + Angles.trnsx(ang, block.translation + 3f), my = b.y + Angles.trnsy(ang, block.translation + 3f);
        float pulse = 1f - 0.18f * Mathf.absin(Time.time + b.id, 3.5f - 2.5f * k, 1f);
        float a = Math.min(1f, amount);

        Draw.z(zTop);
        Draw.blend(Blending.additive);
        Draw.color(glowColor.r, glowColor.g, glowColor.b, Math.min(1f, k * 0.75f * pulse * a));
        float g = 9f + 24f * k;
        Draw.rect(Puffs.soft(), mx, my, g, g);
        Draw.color(core.r, core.g, core.b, Math.min(1f, k * pulse * a));
        Fill.circle(mx, my, 1f + 2.6f * k * pulse);
        //кольцо стягивается к дулу по мере накопления
        Draw.color(glowColor.r, glowColor.g, glowColor.b, k * 0.75f * a);
        Lines.stroke(0.6f + 0.9f * k);
        Lines.circle(mx, my, 3.5f + 16f * (1f - k));
        //ствол раскаляется от казённой части к дулу
        trail(mx, my, ang, block.translation + 14f, 3f + 3f * k, glowColor, k * 0.6f * a);
        //кольца вдоль ствола сбегаются к дулу
        for(int i = 0; i < 3; i++){
            float p = (Time.time / (34f - 16f * k) + i / 3f) % 1f;
            float back = (1f - p) * 22f;
            float x = mx - Angles.trnsx(ang, back), y = my - Angles.trnsy(ang, back);
            Draw.color(glowColor.r, glowColor.g, glowColor.b, k * (0.3f + 0.7f * p) * a);
            Lines.stroke(0.9f + 1.5f * k);
            float half = 5f + 4.5f * (1f - p);
            Lines.line(x + Angles.trnsx(ang + 90f, half), y + Angles.trnsy(ang + 90f, half),
                x + Angles.trnsx(ang - 90f, half), y + Angles.trnsy(ang - 90f, half));
        }
        //искорки тянутся к дулу
        for(int i = 0; i < 9; i++){
            float p = (Time.time / 26f + i / 9f + b.id * 0.13f) % 1f;
            float dir = i * 40f + b.id * 23f + Time.time * 1.4f;
            float rad = (1f - p) * (15f + 12f * k);
            float x = mx + Angles.trnsx(dir, rad), y = my + Angles.trnsy(dir, rad);
            Draw.color(core.r, core.g, core.b, k * p * a);
            Lines.stroke(1f);
            Lines.lineAngle(x, y, dir + 180f, 2f + 4f * p);
        }
        Draw.blend();
    }

    static void add(float x, float y, float rot, float size, boolean receive){
        if(blasts.size >= 40) blasts.remove(0);
        Blast b = new Blast();
        b.x = x;
        b.y = y;
        b.rot = rot;
        b.size = size;
        b.receive = receive;
        blasts.add(b);
    }

    /** Вспышки выстрелов/приёма и следы летящих снарядов — раз в кадр, не по постройкам. */
    static void draw(Rect view, float amount){
        float a = Math.min(1.4f, amount);
        Draw.z(zTop);
        Draw.blend(Blending.additive);
        for(int i = blasts.size - 1; i >= 0; i--){
            Blast b = blasts.get(i);
            b.age += Industry.dt;
            float life = b.receive ? 26f : 22f;
            float t = b.age / life;
            if(t >= 1f){
                blasts.remove(i);
                continue;
            }
            float q = 1f - t;
            //волна воздуха живёт недолго, и подавать её надо каждый кадр: список волн очищается
            if(b.age < 18f){
                float w = b.age / 18f;
                Blasts.addWave(b.x, b.y, (5f + 34f * w) * b.size, (b.receive ? 3.5f : 4.5f) * (1f - w), 9f);
            }
            float flash = Mathf.clamp(1f - b.age / 8f);
            if(flash > 0f){
                Draw.color(core.r, core.g, core.b, Math.min(1f, flash * 0.9f * a));
                float r = (b.receive ? 34f : 28f) * b.size;
                Draw.rect(Puffs.soft(), b.x, b.y, r, r);
            }
            //кольцо: при выстреле — вытянуто поперёк ствола, при приёме — круг от удара
            Draw.color(glowColor.r, glowColor.g, glowColor.b, Math.min(1f, q * 0.85f * a));
            Lines.stroke(0.5f + 2.2f * q);
            if(b.receive){
                Lines.circle(b.x, b.y, (6f + 24f * (1f - q * q)) * b.size);
            }else{
                float rw = (3f + 15f * (1f - q * q)) * b.size, rl = rw * 0.35f;
                float cx = b.x + Angles.trnsx(b.rot, 9f * t), cy = b.y + Angles.trnsy(b.rot, 9f * t);
                float px = 0f, py = 0f;
                for(int k = 0; k <= 24; k++){
                    float ph = k * 15f;
                    float lx = Mathf.cosDeg(ph) * rl, ly = Mathf.sinDeg(ph) * rw;
                    float x = cx + Angles.trnsx(b.rot, lx, ly), y = cy + Angles.trnsy(b.rot, lx, ly);
                    if(k > 0) Lines.line(px, py, x, y);
                    px = x;
                    py = y;
                }
                //язык пламени вперёд
                Draw.color(core.r, core.g, core.b, Math.min(1f, q * q * a));
                float len = 22f * b.size * (0.6f + 0.4f * t), wid = 4.5f * q * b.size;
                Fill.tri(b.x + Angles.trnsx(b.rot + 90f, wid), b.y + Angles.trnsy(b.rot + 90f, wid),
                    b.x + Angles.trnsx(b.rot - 90f, wid), b.y + Angles.trnsy(b.rot - 90f, wid),
                    b.x + Angles.trnsx(b.rot, len), b.y + Angles.trnsy(b.rot, len));
            }
        }

        for(Bullet bolt : Groups.bullet){
            if(!(bolt.type instanceof MassDriverBolt) || !(bolt.data instanceof MassDriver.DriverBulletData data) || data.from == null) continue;
            float len = Math.min(70f, bolt.dst(data.from) - 2f);
            if(len <= 4f) continue;
            float ang = bolt.rotation();
            float bx = bolt.x - Angles.trnsx(ang, len), by = bolt.y - Angles.trnsy(ang, len);
            if(Math.max(bolt.x, bx) < view.x || Math.min(bolt.x, bx) > view.x + view.width
                || Math.max(bolt.y, by) < view.y || Math.min(bolt.y, by) > view.y + view.height) continue;
            trail(bolt.x, bolt.y, ang, len, 5.5f, glowColor, 0.6f * a);
            trail(bolt.x, bolt.y, ang, len * 0.55f, 2.2f, core, 0.85f * a);
            Draw.color(glowColor.r, glowColor.g, glowColor.b, Math.min(1f, 0.5f * a));
            Draw.rect(Puffs.soft(), bolt.x, bolt.y, 18f, 18f);
        }
        Draw.blend();
    }

    /** Вспышки выстрела и приёма для слоя света (он забирает их сам, см. Lights.collectFlashes). */
    static void lights(){
        if(Puffs.amount(FxSettings.driver) <= 0f) return;
        for(int i = 0; i < blasts.size; i++){
            Blast b = blasts.get(i);
            float flash = 1f - b.age / 8f;
            if(flash > 0f) Lights.addFlash(b.x, b.y, 90f * b.size, flash, glowColor);
        }
    }

    /** Клин, гаснущий к хвосту. */
    static void trail(float x, float y, float ang, float len, float width, Color c, float alpha){
        float ox = Angles.trnsx(ang + 90f, width / 2f), oy = Angles.trnsy(ang + 90f, width / 2f);
        float tx = x - Angles.trnsx(ang, len), ty = y - Angles.trnsy(ang, len);
        float head = Color.toFloatBits(c.r, c.g, c.b, Math.min(1f, alpha)), tail = Color.toFloatBits(c.r, c.g, c.b, 0f);
        Fill.quad(x + ox, y + oy, head, x - ox, y - oy, head, tx, ty, tail, tx, ty, tail);
    }
}
