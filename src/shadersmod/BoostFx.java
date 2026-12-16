package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.util.Time;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.world.blocks.production.Pump;
import mindustry.world.meta.BlockGroup;

/**
 * Ускоряющий проектор: по краю каждой ускоренной постройки бежит искра с хвостом — чем сильнее ускорение, тем быстрее.
 * На конвейерах, трубах и прочей перевозке только на каждой третьей клетке и тусклее, чтобы не рябило.
 */
final class BoostFx{
    static final Color tail = Color.valueOf("ff9a4a"), head = Color.valueOf("fff0c8");
    static final int steps = 6;

    private BoostFx(){}

    static void block(Building b, float amount){
        if(Industry.ppu < 1f) return;
        //насосы числятся в той же группе, что и трубы, но это производство — они в полную силу
        boolean transport = b.block.group == BlockGroup.transportation || b.block.group == BlockGroup.liquids && !(b.block instanceof Pump);
        if(transport && b.block.size == 1 && b.id % 3 != 0) return;

        float ts = b.timeScale();
        float a = Math.min(1f, amount) * (transport ? 0.55f : 1f);
        float half = b.block.size * 4f - 0.9f, per = half * 8f;
        float speed = 0.25f + (ts - 1f) * 0.7f;
        float len = Math.min(per * 0.32f, 8f + b.block.size * 3f);
        float start = Mathf.randomSeed(b.id * 53L, 0f, per);
        //у крупных две искры напротив друг друга
        int n = b.block.size >= 2 ? 2 : 1;

        Draw.z(Layer.effect + 0.01f);
        Draw.blend(Blending.additive);
        for(int k = 0; k < n; k++){
            float d = start + Time.time * speed + per * k / n;
            float px = pointX(b.x, half, d), py = pointY(b.y, half, d);
            for(int i = 1; i <= steps; i++){
                float f = 1f - (i - 1f) / steps;
                float x = pointX(b.x, half, d - len * i / steps), y = pointY(b.y, half, d - len * i / steps);
                Draw.color(tail.r, tail.g, tail.b, 0.95f * f * a);
                Lines.stroke(0.4f + 1.1f * f);
                Lines.line(px, py, x, y);
                px = x;
                py = y;
            }
            float hx = pointX(b.x, half, d), hy = pointY(b.y, half, d);
            //ореол слоем ниже: своя текстура, так все ореолы уходят одной пачкой
            Draw.z(Layer.effect + 0.006f);
            Draw.color(tail.r, tail.g, tail.b, 0.6f * a);
            Draw.rect(Puffs.soft(), hx, hy, 6f, 6f);
            Draw.z(Layer.effect + 0.01f);
            Draw.color(head.r, head.g, head.b, a);
            Fill.circle(hx, hy, 0.75f);
            if(!transport && Industry.chance(0.012f * (ts - 1f), amount)){
                Puffs.spark(hx, hy, Mathf.angle(hx - b.x, hy - b.y) + Mathf.range(35f), Mathf.random(0.4f, 1.1f), Mathf.random(8f, 14f));
            }
        }
        Draw.blend();
    }

    /** Точка на краю квадрата по пройденному пути d: низ → право → верх → лево. */
    static float pointX(float cx, float half, float d){
        float side = half * 2f, m = Mathf.mod(d, side * 4f), t = m % side;
        return switch((int)(m / side)){
            case 0 -> cx - half + t;
            case 1 -> cx + half;
            case 2 -> cx + half - t;
            default -> cx - half;
        };
    }

    static float pointY(float cy, float half, float d){
        float side = half * 2f, m = Mathf.mod(d, side * 4f), t = m % side;
        return switch((int)(m / side)){
            case 0 -> cy - half;
            case 1 -> cy - half + t;
            case 2 -> cy + half;
            default -> cy + half - t;
        };
    }
}
