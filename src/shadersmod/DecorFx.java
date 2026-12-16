package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.util.Time;
import mindustry.content.Liquids;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.world.blocks.distribution.Conveyor;
import mindustry.world.blocks.liquid.Conduit;
import mindustry.world.blocks.liquid.LiquidRouter;
import mindustry.world.blocks.power.Battery;
import mindustry.world.blocks.power.SolarGenerator;
import mindustry.world.blocks.production.Incinerator;
import mindustry.world.blocks.production.ItemIncinerator;
import mindustry.world.blocks.production.Pump;
import mindustry.world.meta.BlockGroup;

/**
 * Мелочи: разряды в электрическом мусоросжигателе и брызги расплава в шлаковом, разряды по полным
 * аккумуляторам, блик на солнечных панелях
 * (днём; у горизонта тёплый), пар и пузыри над насосами и баками со шлаком.
 */
final class DecorFx{
    static final Color plasma = Color.valueOf("4fa4ff"), melt = Color.valueOf("ff7a24"),
        spark = Color.valueOf("fbd367"), slag = Color.valueOf("ff9a50");

    private DecorFx(){}

    static void visit(Building b, float amount){
        if(b instanceof Incinerator.IncineratorBuild inc){
            if(Industry.seen(b)) zapper(b, inc.heat, amount);
        }else if(b instanceof ItemIncinerator.ItemIncineratorBuild){
            if(Industry.seen(b) && b.efficiency > 0f && b.enabled) melter(b, amount);
        }else if(b instanceof Battery.BatteryBuild){
            if(Industry.seen(b)) battery(b, amount);
        }else if(b instanceof SolarGenerator.SolarGeneratorBuild panel){
            if(Industry.seen(b)) solar(b, panel.productionEfficiency, amount);
        }else if(b.liquids != null && (b.block instanceof Pump || b.block instanceof LiquidRouter)
            && b.liquids.current() == Liquids.slag && Industry.seen(b)){
            slag(b, amount);
        }
    }

    // ---------- мусоросжигатель ----------

    /** Что-то подаётся: у жжения нет своего признака, смотрим на тех, кто смотрит в сжигатель. */
    static boolean fed(Building b){
        for(Building o : b.proximity){
            if(o instanceof Conveyor.ConveyorBuild belt){
                if(belt.len > 0 && o.front() == b) return true;
            }else if(o.block.group == BlockGroup.transportation){
                if(o.items != null && o.items.total() > 0 && (!o.block.rotate || o.front() == b)) return true;
            }else if(o.block instanceof Conduit){
                if(o.liquids.currentAmount() > 0.05f && o.front() == b) return true;
            }
        }
        return false;
    }

    /** Электрический: огня тут нечему гореть — дуги бьют в ядро, а предметы рассыпаются на искры. */
    static void zapper(Building b, float heat, float amount){
        if(heat < 0.3f) return;
        boolean fed = fed(b);
        float a = Math.min(1f, amount) * heat;
        float t = Time.time + Mathf.randomSeed(b.id * 61L, 0f, 100f);
        float pulse = Mathf.absin(t, fed ? 2.2f : 5f, 1f);

        Draw.z(Layer.effect - 0.1f);
        Draw.blend(Blending.additive);
        Draw.color(plasma.r, plasma.g, plasma.b, ((fed ? 0.22f : 0.14f) + 0.1f * pulse) * a);
        float glow = 9f + (fed ? 4f : 1f) * pulse;
        Draw.rect(Puffs.soft(), b.x, b.y, glow, glow);

        Draw.blend();

        if(Industry.ppu >= 1f){
            //дуги от стенок к ядру, форма меняется каждые несколько тиков; смешивание обычное:
            //поверх светлого ядра добавочное выгорало в белое пятно
            Draw.z(Layer.effect - 0.05f);
            long step = (long)(t / 5f);
            int arcs = fed ? 2 : 1;
            for(int i = 0; i < arcs; i++){
                long seed = b.id * 613L + step * 29L + i * 7L;
                if(!fed && Mathf.randomSeed(seed, 0f, 1f) > 0.2f) continue;
                float ang = Mathf.randomSeed(seed + 1, 0f, 180f) + i * 180f;
                float cos = Mathf.cosDeg(ang), sin = Mathf.sinDeg(ang);
                float px = b.x + cos * 3.9f, py = b.y + sin * 3.9f;
                for(int j = 1; j <= 3; j++){
                    float r = 3.9f - 2.6f * j / 3f;
                    float side = j == 3 ? 0f : Mathf.randomSeedRange(seed + 10 + j, 1f);
                    float x = b.x + cos * r - sin * side, y = b.y + sin * r + cos * side;
                    Draw.color(plasma.r, plasma.g, plasma.b, a);
                    Lines.stroke(0.8f);
                    Lines.line(px, py, x, y);
                    Draw.color(0.85f, 0.95f, 1f, a);
                    Lines.stroke(0.25f);
                    Lines.line(px, py, x, y);
                    px = x;
                    py = y;
                }
                Draw.color(plasma.r, plasma.g, plasma.b, a);
                Fill.circle(b.x + cos * 3.9f, b.y + sin * 3.9f, 0.6f);
            }
        }

        if(fed){
            Industry.active++;
            if(Industry.ppu >= 1f){
                //частицы распавшегося предмета: разлетаются от ядра и гаснут
                Draw.z(Layer.effect + 0.02f);
                for(int i = 0; i < 6; i++){
                    float raw = t / 34f + i / 6f;
                    float p = raw % 1f;
                    float ang = Mathf.randomSeed(b.id * 131L + (long)raw * 17L + i, 0f, 360f);
                    float d = 1.2f + 6.5f * Mathf.sqrt(p);
                    float white = Mathf.clamp(1f - p * 2f);
                    Draw.color(Mathf.lerp(plasma.r, 1f, white), Mathf.lerp(plasma.g, 1f, white), 1f, (1f - p * p) * a);
                    Fill.square(b.x + Mathf.cosDeg(ang) * d, b.y + Mathf.sinDeg(ang) * d, 0.2f + 0.6f * (1f - p), 45f);
                }
            }
        }
        Industry.light(b.x, b.y, 24f, (fed ? 0.4f : 0.2f) * a, plasma);
    }

    /** Шлаковый: кипящий расплав в середине и брызги, когда в него падают предметы. */
    static void melter(Building b, float amount){
        boolean fed = fed(b);
        float a = Math.min(1f, amount);
        float t = Time.time + Mathf.randomSeed(b.id * 61L, 0f, 100f);
        float pulse = Mathf.absin(t, fed ? 3f : 7f, 1f);

        Draw.z(Layer.effect - 0.1f);
        Draw.blend(Blending.additive);
        Draw.color(melt.r, melt.g, melt.b, ((fed ? 0.3f : 0.16f) + 0.1f * pulse) * a);
        Draw.rect(Puffs.soft(), b.x, b.y, 11f, 11f);
        Draw.blend();

        //расплав рисуется обычным смешиванием: при добавочном он выгорает в белый
        Draw.color(melt.r, melt.g, melt.b, a);
        Fill.circle(b.x, b.y, 1.6f + 0.25f * pulse);
        float hot = (t / 26f) % 1f;
        long boil = (long)(t / 26f);
        Draw.color(1f, 0.74f, 0.28f, (1f - hot * 0.6f) * a);
        Fill.circle(b.x + Mathf.randomSeedRange(b.id * 7L + boil, 0.8f), b.y + Mathf.randomSeedRange(b.id * 11L + boil, 0.8f), 0.3f + 0.7f * hot);

        if(Industry.ppu >= 1f){
            //капли вылетают дугой и падают обратно, остывая из жёлтых в тёмно-красные
            Draw.z(Layer.effect + 0.02f);
            int drops = fed ? 5 : 1;
            float period = fed ? 30f : 110f;
            for(int i = 0; i < drops; i++){
                float raw = t / period + i / (float)drops;
                float p = raw % 1f;
                if(!fed) p *= 2.5f;
                if(p > 1f) continue;
                long seed = b.id * 149L + (long)raw * 23L + i;
                float ang = Mathf.randomSeed(seed, 0f, 360f);
                float far = Mathf.randomSeed(seed + 1, 2.5f, fed ? 6f : 3.5f);
                float high = Mathf.randomSeed(seed + 2, 2f, fed ? 5.5f : 3f);
                float x = b.x + Mathf.cosDeg(ang) * far * p;
                float y = b.y + Mathf.sinDeg(ang) * far * p * 0.6f + high * 4f * p * (1f - p);
                Draw.color(Mathf.lerp(1f, 0.72f, p), Mathf.lerp(0.78f, 0.18f, p), Mathf.lerp(0.3f, 0.07f, p), (1f - p * p * 0.7f) * a);
                Fill.circle(x, y, 0.95f - 0.45f * p);
            }
        }
        if(fed) Industry.active++;
        Industry.light(b.x, b.y, 24f, (fed ? 0.4f : 0.22f) * a, melt);
    }

    // ---------- аккумулятор ----------

    static void battery(Building b, float amount){
        if(b.power == null || b.power.status < 0.985f || Industry.ppu < 1f) return;
        int size = b.block.size;
        float half = size * 4f - 1.5f, a = Math.min(1f, amount);
        int arcs = size >= 3 ? 2 : 1;
        for(int i = 0; i < arcs; i++){
            float t = (Time.time + Mathf.randomSeed(b.id * 17L + i, 0f, 200f)) / 7f;
            long step = (long)t;
            long seed = b.id * 911L + step * 37L + i;
            //разряд — изредка: на большом поле аккумуляторов их и так много
            if(Mathf.randomSeed(seed, 0f, 1f) > (size >= 3 ? 0.16f : 0.06f) * Math.min(amount, 1.5f) * Math.max(Industry.rate, 0.4f)) continue;
            float x1 = b.x + Mathf.randomSeedRange(seed + 1, half), y1 = b.y + Mathf.randomSeedRange(seed + 2, half);
            float x2 = b.x + Mathf.randomSeedRange(seed + 3, half), y2 = b.y + Mathf.randomSeedRange(seed + 4, half);

            Draw.z(Layer.effect + 0.01f);
            Draw.blend(Blending.additive);
            float px = x1, py = y1;
            for(int j = 1; j <= 5; j++){
                float f = j / 5f;
                float x = Mathf.lerp(x1, x2, f) + (j == 5 ? 0f : Mathf.randomSeedRange(seed + 10 + j, 2.2f));
                float y = Mathf.lerp(y1, y2, f) + (j == 5 ? 0f : Mathf.randomSeedRange(seed + 20 + j, 2.2f));
                Draw.color(spark.r, spark.g, spark.b, 0.55f * a);
                Lines.stroke(1.6f);
                Lines.line(px, py, x, y);
                Draw.color(1f, 1f, 0.95f, a);
                Lines.stroke(0.5f);
                Lines.line(px, py, x, y);
                px = x;
                py = y;
            }
            Draw.color(spark.r, spark.g, spark.b, 0.7f * a);
            Draw.rect(Puffs.soft(), x1, y1, 4.5f, 4.5f);
            Draw.rect(Puffs.soft(), x2, y2, 4.5f, 4.5f);
            Draw.blend();
            Industry.light((x1 + x2) / 2f, (y1 + y2) / 2f, 18f + 6f * size, 0.3f * a, spark);
        }
    }

    // ---------- солнечная панель ----------

    static final float glintPeriod = 460f, glintTime = 60f;
    static final float[] polyA = new float[24], polyB = new float[24];

    static void solar(Building b, float efficiency, float amount){
        if(efficiency < 0.05f || Industry.ppu < 0.8f) return;
        boolean sun = Shadows.bySun;
        float nx = sun ? Shadows.sunX : 0.7071f, ny = sun ? Shadows.sunY : 0.7071f;
        //блик идёт по всему полю панелей одной волной
        float wave = Time.time - (b.x * nx + b.y * ny) * 0.8f;
        float local = Mathf.mod(wave, glintPeriod);
        if(local > glintTime) return;
        float p = local / glintTime;
        float half = b.block.size * 4f - 1.2f;
        float span = half * (Math.abs(nx) + Math.abs(ny));
        float wide = 1.2f + half * 0.28f;
        float d = Mathf.lerp(-span - wide, span + wide, p);
        //низкое солнце (или сумерки, где тени по солнцу не считаются) — блик тёплый
        float low = sun ? Mathf.clamp((Shadows.sunLength - 0.8f) / 1.2f) : Mathf.clamp(1f - efficiency);
        float g = Mathf.lerp(1f, 0.72f, low), bl = Mathf.lerp(1f, 0.4f, low);
        float a = Math.min(1f, amount) * Mathf.clamp(efficiency * 1.2f);

        Draw.z(Layer.blockOver + 0.2f);
        Draw.blend(Blending.additive);
        Draw.color(0.8f + 0.2f * low, 0.9f * g, bl, 0.14f * a);
        strip(b.x, b.y, half, nx, ny, d - wide, d + wide);
        Draw.color(1f, g, bl, 0.18f * a);
        strip(b.x, b.y, half, nx, ny, d - wide * 0.55f, d + wide * 0.55f);
        Draw.color(1f, Mathf.lerp(g, 1f, 0.5f), Mathf.lerp(bl, 1f, 0.5f), 0.32f * a);
        strip(b.x, b.y, half, nx, ny, d - wide * 0.16f, d + wide * 0.16f);
        //искорка на дальнем углу, когда полоса доходит до него. Не у всех и каждый раз у разных:
        //иначе поле мелких панелей вспыхивает рядами звёздочек
        float end = Mathf.clamp(1f - Math.abs(p - 0.78f) / 0.16f);
        long cycle = (long)Math.floor(wave / glintPeriod);
        if(end > 0f && Mathf.randomSeed(b.id * 131L + cycle, 0f, 1f) < (b.block.size >= 3 ? 0.8f : 0.14f)){
            float x = b.x + (nx >= 0f ? half : -half) * 0.75f, y = b.y + (ny >= 0f ? half : -half) * 0.75f;
            Draw.color(1f, g, bl, end * a);
            Lines.stroke(0.6f);
            Lines.lineAngleCenter(x, y, 0f, 7f * end);
            Lines.lineAngleCenter(x, y, 90f, 7f * end);
            Draw.rect(Puffs.soft(), x, y, 7f * end, 7f * end);
        }
        Draw.blend();
    }

    /** Полоса d0 ≤ (точка·n) ≤ d1, обрезанная по квадрату панели. */
    static void strip(float cx, float cy, float half, float nx, float ny, float d0, float d1){
        polyA[0] = -half; polyA[1] = -half;
        polyA[2] = half; polyA[3] = -half;
        polyA[4] = half; polyA[5] = half;
        polyA[6] = -half; polyA[7] = half;
        int n = clip(polyA, 4, polyB, nx, ny, d0);
        n = clip(polyB, n, polyA, -nx, -ny, -d1);
        for(int i = 1; i + 1 < n; i++){
            Fill.tri(cx + polyA[0], cy + polyA[1], cx + polyA[i * 2], cy + polyA[i * 2 + 1],
                cx + polyA[i * 2 + 2], cy + polyA[i * 2 + 3]);
        }
    }

    /** Отсечение выпуклого многоугольника полуплоскостью (точка·n ≥ min). Возвращает число вершин. */
    static int clip(float[] in, int n, float[] out, float nx, float ny, float min){
        int m = 0;
        for(int i = 0; i < n; i++){
            float ax = in[i * 2], ay = in[i * 2 + 1];
            float bx = in[(i + 1) % n * 2], by = in[(i + 1) % n * 2 + 1];
            float da = ax * nx + ay * ny - min, db = bx * nx + by * ny - min;
            if(da >= 0f){
                out[m * 2] = ax;
                out[m * 2 + 1] = ay;
                m++;
            }
            if(da >= 0f != db >= 0f){
                float f = da / (da - db);
                out[m * 2] = ax + (bx - ax) * f;
                out[m * 2 + 1] = ay + (by - ay) * f;
                m++;
            }
        }
        return m;
    }

    // ---------- шлак ----------

    static void slag(Building b, float amount){
        float fill = Mathf.clamp(b.liquids.currentAmount() / b.block.liquidCapacity);
        if(fill < 0.08f) return;
        Industry.active++;
        int size = b.block.size;
        float half = size * 4f, a = Math.min(1f, amount);
        float heat = 0.4f + 0.6f * fill;

        Draw.z(Layer.blockOver + 0.3f);
        Draw.blend(Blending.additive);
        Draw.color(slag.r, slag.g * 0.8f, slag.b * 0.5f, (0.2f + 0.08f * Mathf.absin(Time.time + b.id, 14f, 1f)) * heat * a);
        Draw.rect(Puffs.soft(), b.x, b.y, half * 2.8f, half * 2.8f);
        //пузыри вздуваются и лопаются. Без аддитива: на светлом корпусе он выжигает их в белые кольца
        Draw.blend();
        for(int i = 0; i < size * 2; i++){
            float t = (Time.time + Mathf.randomSeed(b.id * 43L + i, 0f, 300f)) / 34f;
            long step = (long)t;
            float p = t - step;
            long seed = b.id * 1021L + step * 29L + i;
            float x = b.x + Mathf.randomSeedRange(seed, half * 0.55f), y = b.y + Mathf.randomSeedRange(seed + 1, half * 0.55f);
            float fade = Mathf.clamp((1f - p) * 2f) * heat * a, r = 0.4f + 1.3f * p;
            Draw.color(1f, 0.42f, 0.1f, 0.85f * fade);
            Fill.circle(x, y, r);
            Draw.color(1f, 0.72f, 0.28f, fade);
            Fill.circle(x - r * 0.25f, y + r * 0.25f, r * 0.5f);
        }
        Draw.color();

        if(Industry.ppu > 1.5f) Haze.add(b.x, b.y + half * 0.7f, half * 1.2f, 0.6f * heat * a, b.id % 100);
        if(Industry.chance(0.035f * heat * (0.4f + 0.6f * size), amount)){
            Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, b.x + Mathf.range(half * 0.6f), b.y + Mathf.range(half * 0.4f),
                Mathf.random(60f, 110f), Puffs.zSmokeGround);
            p.vx = Mathf.range(0.06f) + 0.05f;
            p.vy = Mathf.random(0.2f, 0.42f);
            p.drag = 0.012f;
            p.r0 = Mathf.random(1.2f, 2.2f);
            p.r1 = Mathf.random(4f, 6.5f) * (0.7f + 0.3f * size);
            Puffs.color(p, 0.86f, 0.76f, 0.68f, 0.4f);
        }
        Industry.light(b.x, b.y, half * 2f + 12f, 0.35f * heat * a, slag);
    }
}
