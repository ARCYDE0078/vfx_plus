package shadersmod;

import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.gen.Bullet;
import mindustry.gen.Groups;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.world.blocks.defense.ShockwaveTower;
import mindustry.world.blocks.environment.Floor;

/**
 * Башня ударной волны: волна, которая гнёт картинку, разряды от башни к каждому погашенному снаряду, пыль с земли.
 *
 * Выстрел узнаём по скачку нагрева башни. Погашенных снарядов после него уже нет, поэтому, пока башня почти готова,
 * запоминаем, где летят вражеские пули в её радиусе.
 */
final class ShockFx{
    static final int maxMarks = 24;
    static final float life = 36f, spread = 24f;
    static final Color edge = Color.valueOf("fff2c4");

    static final class Wave{
        float x, y, range, age;
        long seed;
        final float[] marks = new float[maxMarks * 2];
        int count;
    }

    static final Seq<Wave> waves = new Seq<>();
    static final Color tmp = new Color();

    static ShockwaveTower.ShockwaveTowerBuild scanTower;
    static Industry.State scanState;
    static final Cons<Bullet> scan = ShockFx::mark;

    private ShockFx(){}

    static void clear(){
        waves.clear();
        scanTower = null;
        scanState = null;
    }

    static void visit(ShockwaveTower.ShockwaveTowerBuild b, Industry.State s, float amount){
        ShockwaveTower block = (ShockwaveTower)b.block;
        boolean fresh = Industry.fresh(s);
        float heat = b.heat;
        if(!fresh && heat > 0.5f && heat > s.heat + 0.2f) fire(b, block, s, amount);
        s.heat = heat;

        if(Industry.dt <= 0f) return;
        if(s.marks == null) s.marks = new float[maxMarks * 2];
        s.marked = 0;
        if(b.potentialEfficiency <= 0f || b.reloadCounter < block.reload * 0.8f) return;
        scanTower = b;
        scanState = s;
        float r = block.range;
        Groups.bullet.intersect(b.x - r, b.y - r, r * 2f, r * 2f, scan);
        scanTower = null;
        scanState = null;
    }

    static void mark(Bullet bullet){
        if(bullet.team == scanTower.team || !bullet.type.hittable || scanState.marked >= maxMarks) return;
        if(!bullet.within(scanTower, ((ShockwaveTower)scanTower.block).range * 1.1f)) return;
        scanState.marks[scanState.marked * 2] = bullet.x;
        scanState.marks[scanState.marked * 2 + 1] = bullet.y;
        scanState.marked++;
    }

    static void fire(ShockwaveTower.ShockwaveTowerBuild b, ShockwaveTower block, Industry.State s, float amount){
        if(waves.size >= 8) waves.remove(0);
        Wave w = new Wave();
        w.x = b.x;
        w.y = b.y;
        w.range = block.range;
        w.seed = b.id * 77L + (long)Time.time;
        if(s.marks != null){
            w.count = s.marked;
            System.arraycopy(s.marks, 0, w.marks, 0, s.marked * 2);
        }
        waves.add(w);

        for(int i = 0; i < w.count; i++){
            float x = w.marks[i * 2], y = w.marks[i * 2 + 1];
            int n = Industry.count(4f, amount);
            for(int k = 0; k < n; k++){
                Puffs.Puff p = Puffs.spark(x, y, Mathf.random(360f), Mathf.random(0.8f, 2.4f), Mathf.random(10f, 22f));
                Puffs.color(p, 1f, Mathf.random(0.85f, 0.95f), Mathf.random(0.5f, 0.7f), 1f);
            }
        }
        //волна поднимает пыль
        if(Industry.ppu < 1f) return;
        int dust = Industry.count(18f, amount);
        for(int i = 0; i < dust; i++){
            float ang = 360f * i / dust + Mathf.range(10f), r = Mathf.random(14f, block.range * 0.75f);
            float x = b.x + Mathf.cosDeg(ang) * r, y = b.y + Mathf.sinDeg(ang) * r;
            Floor f = Vars.world.floorWorld(x, y);
            if(f != null && !f.isLiquid) Puffs.dust(x, y, ang, 2, Puffs.floorColor(f, tmp), 0.45f);
        }
    }

    /** Волны и разряды — раз в кадр, не по постройкам. */
    static void draw(Rect view, float amount){
        float a = Math.min(1f, amount);
        for(int i = waves.size - 1; i >= 0; i--){
            Wave w = waves.get(i);
            w.age += Industry.dt;
            if(w.age >= life){
                waves.remove(i);
                continue;
            }
            float p = Math.min(1f, w.age / spread), q = 1f - w.age / life;
            float inv = 1f - p;
            float r = w.range * (1f - inv * inv * inv);
            if(w.age < spread) Blasts.addWave(w.x, w.y, r, 5f * inv * Math.min(amount, 1.5f), 12f);
            float out = w.range + 4f;
            if(w.x + out < view.x || w.y + out < view.y || w.x - out > view.x + view.width || w.y - out > view.y + view.height) continue;

            Draw.z(Layer.effect + 0.03f);
            Draw.blend(Blending.additive);
            //полоса за фронтом: к центру тает
            band(w.x, w.y, Math.max(0f, r - 26f), r, Pal.accent, 0f, 0.42f * q * a);
            band(w.x, w.y, r, r + 4f, Pal.accent, 0.42f * q * a, 0f);
            Draw.color(edge.r, edge.g, edge.b, Math.min(1f, q * 1.3f) * a);
            Lines.stroke(0.5f + 2.2f * q);
            Lines.circle(w.x, w.y, r);
            Draw.color(Pal.accent.r, Pal.accent.g, Pal.accent.b, 0.4f * q * a);
            Lines.stroke(1.2f * q + 0.2f);
            Lines.circle(w.x, w.y, r * 0.8f);

            //электрические зубцы по фронту
            long bucket = (long)(w.age / 3f);
            Draw.color(edge.r, edge.g, edge.b, q * a);
            Lines.stroke(0.8f);
            for(int k = 0; k < 10; k++){
                float ang = k * 36f + (w.seed % 36) + Mathf.randomSeedRange(w.seed + bucket * 11 + k, 12f);
                float px = 0f, py = 0f;
                for(int j = 0; j <= 4; j++){
                    float an = ang + (j - 2) * 4.5f;
                    float rr = r + Mathf.randomSeedRange(w.seed + bucket * 131 + k * 7 + j, 3.5f);
                    float x = w.x + Mathf.cosDeg(an) * rr, y = w.y + Mathf.sinDeg(an) * rr;
                    if(j > 0) Lines.line(px, py, x, y);
                    px = x;
                    py = y;
                }
            }

            if(w.age < 10f){
                float f = 1f - w.age / 10f;
                Draw.color(edge.r, edge.g, edge.b, f * a);
                Draw.rect(Puffs.soft(), w.x, w.y, 52f, 52f);
            }
            if(w.age < 14f){
                float f = 1f - w.age / 14f;
                for(int k = 0; k < w.count; k++){
                    float x = w.marks[k * 2], y = w.marks[k * 2 + 1];
                    zap(w.x, w.y, x, y, w.seed + k * 97L + bucket * 3, f * a);
                    Draw.color(edge.r, edge.g, edge.b, f * a);
                    Draw.rect(Puffs.soft(), x, y, 14f, 14f);
                }
            }
            Draw.blend();
            Industry.light(w.x, w.y, r * 0.8f + 24f, 0.8f * q * a, Pal.accent);
        }
    }

    /** Кольцо с прозрачностью, плавно меняющейся от внутреннего края к внешнему. */
    static void band(float x, float y, float r0, float r1, Color c, float a0, float a1){
        int n = 48;
        float c0 = Color.toFloatBits(c.r, c.g, c.b, Math.min(1f, a0)), c1 = Color.toFloatBits(c.r, c.g, c.b, Math.min(1f, a1));
        Draw.color();
        for(int i = 0; i < n; i++){
            float a = 360f * i / n, b = 360f * (i + 1) / n;
            float ax = Mathf.cosDeg(a), ay = Mathf.sinDeg(a), bx = Mathf.cosDeg(b), by = Mathf.sinDeg(b);
            Fill.quad(x + ax * r0, y + ay * r0, c0, x + ax * r1, y + ay * r1, c1,
                x + bx * r1, y + by * r1, c1, x + bx * r0, y + by * r0, c0);
        }
    }

    /** Ломаный разряд: широкое свечение и тонкая светлая жила. */
    static void zap(float x1, float y1, float x2, float y2, long seed, float alpha){
        float dx = x2 - x1, dy = y2 - y1, len = Mathf.len(dx, dy);
        if(len < 4f) return;
        float nx = -dy / len, ny = dx / len;
        int n = 7;
        for(int pass = 0; pass < 2; pass++){
            if(pass == 0){
                Draw.color(Pal.accent.r, Pal.accent.g, Pal.accent.b, 0.45f * alpha);
                Lines.stroke(2.2f);
            }else{
                Draw.color(1f, 0.98f, 0.9f, alpha);
                Lines.stroke(0.6f);
            }
            float px = x1, py = y1;
            for(int i = 1; i <= n; i++){
                float f = i / (float)n;
                float off = i == n ? 0f : Mathf.randomSeedRange(seed + i * 13L, 4.5f);
                float x = x1 + dx * f + nx * off, y = y1 + dy * f + ny * off;
                Lines.line(px, py, x, y);
                px = x;
                py = y;
            }
        }
    }
}
