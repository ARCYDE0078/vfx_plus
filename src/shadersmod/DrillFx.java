package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Geometry;
import arc.math.geom.Point2;
import mindustry.Vars;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.world.Tile;
import mindustry.world.blocks.production.BeamDrill;
import mindustry.world.blocks.production.BurstDrill;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.production.WallCrafter;

/**
 * Буры: насыпь и пыльное пятно цвета руды вокруг (растут, пока бур работает, и медленно заметаются), крошка из-под
 * головки, искры в точках реза у лазерного и взрывного, брызги при охлаждении водой; у ударных — удар с кольцами,
 * трещинами и паром; у плазменных — расплавленное пятно на стене и порода, плывущая по лучу; у стенных дробилок —
 * крошка и пыль у кромки.
 */
final class DrillFx{
    static final float zSpoil = Layer.blockUnder + 0.1f;
    static final float zHot = Layer.blockAdditive + 0.3f;

    static final Rand rand = new Rand();
    static final Color tmp = new Color(), ore = new Color();

    private DrillFx(){}

    /** Цвет руды, чуть осветлённый: уголь и торий на тёмном полу иначе не видно. */
    static Color oreColor(Item item){
        return ore.set(item.color).lerp(Color.white, 0.08f);
    }

    /** Рисунки насыпей в атласе: размеры 1…5, по три на размер. */
    static final int spoilSizes = 5, spoilVariants = 3, spoilCell = 256, spoilCols = 4;
    static TextureRegion[] spoils;

    /** Радиус картинки насыпи в единицах мира для бура такого размера. */
    static float spoilRadius(int blockSize){
        float half = blockSize * Vars.tilesize / 2f;
        return Math.max(2.3f * half, half + 8f);
    }

    /** Насыпь вокруг бура: тёмная подложка, налёт и крупинки цвета руды. Один спрайт на бур, проявляется по growth. */
    static void spoil(float x, float y, int blockSize, int id, Color c, float growth, float amount){
        if(growth <= 0.02f || Industry.ppu < 1.5f) return;
        if(spoils == null) bakeSpoils();
        int size = Math.min(blockSize, spoilSizes);
        float d = spoilRadius(size) * 2f * blockSize / size;
        int first = (size - 1) * spoilVariants;
        float turn = (id / spoilVariants % 4) * 90f;
        Draw.z(zSpoil);
        Draw.color(c.r, c.g, c.b, growth * Math.min(amount, 1f));
        Draw.rect(spoils[first + id % spoilVariants], x, y, d, d, turn);
        //ползунок выше 100% — второй слой крупинок поверх
        if(amount > 1f){
            Draw.color(c.r, c.g, c.b, growth * Math.min(1f, (amount - 1f) * 2f));
            Draw.rect(spoils[first + (id + 1) % spoilVariants], x, y, d, d, turn + 90f);
        }
    }

    /**
     * Насыпи запекаются один раз в серые картинки (цвет руды даёт тонировка, чёрные тени остаются чёрными):
     * крупинки по отдельности — это полсотни квадратов на каждый бур в кадре.
     */
    static void bakeSpoils(){
        int count = spoilSizes * spoilVariants, rows = (count + spoilCols - 1) / spoilCols;
        Pixmap pix = new Pixmap(spoilCell * spoilCols, spoilCell * rows);
        float[] gray = new float[spoilCell * spoilCell], alpha = new float[spoilCell * spoilCell];
        for(int i = 0; i < count; i++){
            int size = i / spoilVariants + 1;
            float half = size * Vars.tilesize / 2f, radius = spoilRadius(size), scl = spoilCell / 2f / radius;
            for(int y = 0; y < spoilCell; y++){
                for(int x = 0; x < spoilCell; x++){
                    float wx = (x + 0.5f) / scl - radius, wy = radius - (y + 0.5f) / scl;
                    int k = y * spoilCell + x;
                    gray[k] = alpha[k] = 0f;
                    over(gray, alpha, k, 0f, 0.2f * softAlpha(Mathf.len(wx, wy + 1f) / (half * 2.1f)));
                    over(gray, alpha, k, 1f, 0.12f * softAlpha(Mathf.len(wx, wy) / (half * 2.3f)));
                }
            }

            rand.setSeed(i * 9173L + 5L);
            int n = 8 + size * 8;
            for(int j = 0; j < n; j++){
                int side = rand.random(3);
                float along = rand.range(half + 2.5f);
                //гуще у самой стенки, реже к краю
                float out = half - 0.3f + rand.random(1f) * rand.random(1f) * 7f;
                float r = rand.random(0.3f, 0.85f);
                float shade = rand.random(0.45f, 0.85f);
                float rot = rand.random(90f);
                float px = side == 0 ? out : side == 2 ? -out : along;
                float py = side == 1 ? out : side == 3 ? -out : along;
                square(gray, alpha, radius, scl, px + 0.35f, py - 0.35f, r, rot, 0f, 0.35f);
                square(gray, alpha, radius, scl, px, py, r, rot, shade, 1f);
            }

            int ox = (i % spoilCols) * spoilCell, oy = (i / spoilCols) * spoilCell;
            for(int y = 0; y < spoilCell; y++){
                for(int x = 0; x < spoilCell; x++){
                    int k = y * spoilCell + x;
                    float g = alpha[k] > 0f ? Mathf.clamp(gray[k] / alpha[k]) : 0f;
                    pix.set(ox + x, oy + y, Color.rgba8888(g, g, g, Mathf.clamp(alpha[k])));
                }
            }
        }

        Texture tex = new Texture(pix, true);
        tex.setFilter(Texture.TextureFilter.mipMapLinearLinear, Texture.TextureFilter.linear);
        pix.dispose();
        spoils = new TextureRegion[count];
        for(int i = 0; i < count; i++){
            spoils[i] = new TextureRegion(tex, (i % spoilCols) * spoilCell, (i / spoilCols) * spoilCell, spoilCell, spoilCell);
        }
    }

    /** Тот же профиль, что у мягкого пятна Puffs.soft(). */
    static float softAlpha(float d){
        if(d >= 1f) return 0f;
        float a = 1f - d * d;
        return a * a;
    }

    /** Наложить цвет поверх пикселя (gray копится умноженным на alpha). */
    static void over(float[] gray, float[] alpha, int k, float g, float a){
        gray[k] = g * a + gray[k] * (1f - a);
        alpha[k] = a + alpha[k] * (1f - a);
    }

    /** Повёрнутый квадрат со сглаженным краем; координаты и r (полусторона) — в единицах мира от центра. */
    static void square(float[] gray, float[] alpha, float radius, float scl, float cx, float cy, float r, float rot, float g, float a){
        float cos = Mathf.cosDeg(rot), sin = Mathf.sinDeg(rot), reach = r * 1.5f;
        int x0 = Math.max(0, (int)((cx - reach + radius) * scl)), x1 = Math.min(spoilCell - 1, (int)((cx + reach + radius) * scl) + 1);
        int y0 = Math.max(0, (int)((radius - cy - reach) * scl)), y1 = Math.min(spoilCell - 1, (int)((radius - cy + reach) * scl) + 1);
        for(int y = y0; y <= y1; y++){
            for(int x = x0; x <= x1; x++){
                float dx = (x + 0.5f) / scl - radius - cx, dy = radius - (y + 0.5f) / scl - cy;
                float cover = Mathf.clamp(0.5f + (r - Math.max(Math.abs(dx * cos + dy * sin), Math.abs(dy * cos - dx * sin))) * scl);
                if(cover > 0f) over(gray, alpha, y * spoilCell + x, g, a * cover);
            }
        }
    }

    static void rotary(Drill.DrillBuild b, Industry.State s){
        Item item = b.dominantItem;
        if(item == null) return;
        boolean fresh = Industry.fresh(s);
        Drill block = (Drill)b.block;
        float dt = Industry.dt, amount = Industry.drills;
        boolean working = b.lastDrillSpeed > 0f && b.warmup > 0.05f;
        if(fresh){
            s.spoil = working ? 1f : 0f;
            s.progress = b.progress;
        }
        if(dt > 0f) s.spoil = Mathf.approach(s.spoil, working ? 1f : 0f, dt / (working ? 1200f : 3600f));

        int size = block.size;
        float half = size * Vars.tilesize / 2f;
        Color c = oreColor(item);
        spoil(b.x, b.y, size, b.id, c, s.spoil, amount);

        boolean boosted = b.optionalEfficiency > 0.05f;
        Liquid liquid = boosted && b.liquids != null ? b.liquids.current() : null;
        if(liquid != null && working){
            //мокрое пятно под буром с водяным охлаждением
            Draw.z(zSpoil + 0.02f);
            Draw.color(liquid.color.r, liquid.color.g, liquid.color.b, 0.14f * Math.min(amount, 1f));
            Draw.rect(Puffs.soft(), b.x, b.y, half * 3.6f, half * 3.6f);
        }

        if(!working){
            s.progress = b.progress;
            return;
        }
        Industry.active++;
        float warm = Mathf.clamp(b.warmup, 0f, 1.5f);
        float rot = (b.timeDrilled * block.rotateSpeed) % 360f;
        boolean laser = block.hasPower && block.tier >= 4;

        //точки реза: две раскалённые точки ходят вместе с головкой
        if(laser){
            TextureRegion soft = Puffs.soft();
            float flick = 0.8f + 0.2f * Mathf.sin(Industry.time / 2.3f + b.id);
            float a = Math.min(1f, warm) * Math.min(amount, 1.3f);
            Draw.z(zHot);
            Draw.blend(Blending.additive);
            for(int j = 0; j < 2; j++){
                float ang = rot + j * 180f;
                float px = b.x + Mathf.cosDeg(ang) * half * 0.42f, py = b.y + Mathf.sinDeg(ang) * half * 0.42f;
                Draw.color(1f, 0.55f, 0.18f, Math.min(1f, 0.5f * a * flick));
                Draw.rect(soft, px, py, 5.5f, 5.5f);
                Draw.color(1f, 0.9f, 0.65f, Math.min(1f, 0.75f * a));
                Draw.rect(soft, px, py, 2.2f, 2.2f);
                //дуга прожига позади точки
                for(int k = 1; k <= 5; k++){
                    float back = ang - k * 11f;
                    Draw.color(1f, 0.45f - k * 0.05f, 0.1f, 0.26f * a * (1f - k / 6f));
                    Draw.rect(soft, b.x + Mathf.cosDeg(back) * half * 0.42f, b.y + Mathf.sinDeg(back) * half * 0.42f, 3.5f, 3.5f);
                }
                if(Industry.chance(0.14f * warm, amount)){
                    Grit.spark(px, py, ang + 70f + Mathf.range(30f), Mathf.random(0.8f, 1.9f), Mathf.random(10f, 22f),
                        Mathf.random(2f, 3.6f), 1f, Mathf.random(0.65f, 0.9f), 0.4f);
                }
            }
            Draw.blend();
            if(Vars.state.rules.lighting) Drawf.light(b.x, b.y, half * 2.6f, tmp.set(1f, 0.6f, 0.25f, 1f), 0.45f * Math.min(1f, a));
        }

        if(dt <= 0f || Industry.ppu < 1.2f){
            s.progress = b.progress;
            return;
        }

        //крошка из-под головки: наружу и по ходу вращения
        float heft = Mathf.sqrt(size / 2f);
        if(Industry.chance(0.02f * size * warm * (boosted ? 1.5f : 1f), amount)){
            float ang = rot + Mathf.random(3) * 90f + Mathf.range(25f);
            float r = half * 0.4f;
            Grit.Grain p = Grit.chip(b.x + Mathf.cosDeg(ang) * r, b.y + Mathf.sinDeg(ang) * r, ang + Mathf.random(10f, 55f),
                Mathf.random(0.2f, 0.45f) * heft, Mathf.random(0.5f, 1f), Mathf.random(0.4f, 0.72f) * (0.85f + heft * 0.2f), c, Mathf.random(0.75f, 1.05f));
            p.lifetime = Mathf.random(32f, 58f);
        }
        if(Industry.chance(0.018f * size * warm, amount) && !boosted){
            float ang = Mathf.random(360f);
            Grit.dust(b.x + Mathf.cosDeg(ang) * half * 0.6f, b.y + Mathf.sinDeg(ang) * half * 0.6f, ang, Mathf.random(0.15f, 0.4f),
                1.5f, half * 0.7f + 2f, Mathf.random(45f, 80f),
                Mathf.lerp(c.r, 0.66f, 0.45f), Mathf.lerp(c.g, 0.62f, 0.45f), Mathf.lerp(c.b, 0.56f, 0.45f), 0.28f);
        }
        if(liquid != null && Industry.chance(0.12f * size * warm * Mathf.clamp(b.optionalEfficiency), amount)){
            float ang = rot * 1.7f + Mathf.random(360f);
            tmp.set(liquid.color).lerp(Color.white, 0.45f);
            Grit.spray(b.x + Mathf.cosDeg(ang) * half * 0.45f, b.y + Mathf.sinDeg(ang) * half * 0.45f, ang + 40f,
                Mathf.random(0.35f, 0.8f), Mathf.random(0.5f, 1f), Mathf.random(0.45f, 0.75f), tmp.r, tmp.g, tmp.b);
        }

        //порция руды — пара кусков покрупнее; у быстрых буров порции идут сплошняком, поэтому не чаще раза в секунду
        float delay = block.getDrillTime(item);
        s.cool = Math.max(0f, s.cool - dt);
        if(!fresh && b.progress < s.progress - delay * 0.5f && s.cool <= 0f){
            s.cool = 60f;
            int n = Industry.count(size * 0.6f, amount);
            for(int i = 0; i < n; i++){
                float ang = Mathf.random(360f);
                Grit.chip(b.x, b.y, ang, Mathf.random(0.35f, 0.7f) * heft, Mathf.random(1f, 1.6f), Mathf.random(0.65f, 1f), c, 1f);
            }
        }
        s.progress = b.progress;

        //взрывной бур вдобавок глухо бухает: кольцо пыли из-под корпуса
        if(size >= 4){
            s.emit += dt * warm;
            if(s.emit > 55f){
                s.emit = 0f;
                Grit.ripple(b.x, b.y, half * 0.8f, half + 11f, 2.2f, 30f, Grit.zDust, 0.75f, 0.7f, 0.62f, 0.45f * Math.min(1f, amount));
                int n = Industry.count(10, amount);
                for(int i = 0; i < n; i++){
                    float ang = i * 360f / n + Mathf.range(15f);
                    Grit.dust(b.x + Mathf.cosDeg(ang) * half, b.y + Mathf.sinDeg(ang) * half, ang, Mathf.random(0.4f, 0.8f),
                        1.5f, 5.5f, Mathf.random(35f, 60f), 0.66f, 0.62f, 0.56f, 0.4f);
                }
            }
        }
    }

    static void burstDrill(BurstDrill.BurstDrillBuild b, Industry.State s){
        Item item = b.dominantItem;
        if(item == null) return;
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.drills;
        boolean working = b.lastDrillSpeed > 0f;
        if(fresh){
            s.spoil = working ? 1f : 0f;
            s.invert = b.invertTime;
        }
        if(dt > 0f) s.spoil = Mathf.approach(s.spoil, working ? 1f : 0f, dt / (working ? 1200f : 3600f));

        int size = b.block.size;
        float half = size * Vars.tilesize / 2f;
        Color c = oreColor(item);
        spoil(b.x, b.y, size, b.id, c, s.spoil, amount);

        if(dt > 0f){
            if(!fresh && b.invertTime > s.invert + 0.3f) impact(b, c, amount);
            s.invert = b.invertTime;
        }
        if(!working) return;
        Industry.active++;

        //заряд перед ударом: в центре копится свет, грунт у кромки дрожит
        float charge = Mathf.clamp(b.smoothProgress);
        float c3 = charge * charge * charge;
        float a = c3 * Math.min(amount, 1.3f);
        if(a > 0.02f){
            float shake = Mathf.sin(Industry.time * 2.1f + b.id) * 0.5f * c3;
            Draw.z(zHot);
            Draw.blend(Blending.additive);
            Draw.color(Mathf.lerp(c.r, 1f, 0.35f), Mathf.lerp(c.g, 0.7f, 0.35f), Mathf.lerp(c.b, 0.45f, 0.35f), Math.min(1f, 0.5f * a));
            float d = half * (1.1f + 0.8f * c3);
            Draw.rect(Puffs.soft(), b.x + shake, b.y, d, d);
            Draw.blend();
        }
        if(dt <= 0f || Industry.ppu < 1.2f) return;
        if(Industry.chance(c3 * 0.6f, amount)){
            int side = Mathf.random(3);
            float along = Mathf.range(half);
            float px = b.x + (side == 0 ? half : side == 2 ? -half : along), py = b.y + (side == 1 ? half : side == 3 ? -half : along);
            Grit.dust(px, py, side * 90f + Mathf.range(30f), Mathf.random(0.15f, 0.35f), 1f, 4f, Mathf.random(25f, 45f), 0.66f, 0.62f, 0.56f, 0.45f);
        }
        if(charge > 0.7f && Industry.chance((charge - 0.7f) * 1.2f, amount)){
            float ang = Mathf.random(360f);
            Grit.spark(b.x, b.y, ang, Mathf.random(0.6f, 1.4f), Mathf.random(14f, 24f), 2.5f, 1f, 0.8f, 0.45f);
        }
    }

    /** Удар ударного бура. */
    static void impact(BurstDrill.BurstDrillBuild b, Color c, float amount){
        int size = b.block.size;
        float half = size * Vars.tilesize / 2f;
        Grit.glow(b.x, b.y, half * 0.8f, half * 2.4f, 24f, Mathf.lerp(c.r, 1f, 0.55f), Mathf.lerp(c.g, 0.85f, 0.55f), Mathf.lerp(c.b, 0.6f, 0.55f),
            Math.min(1f, 0.75f * amount));
        if(Vars.state.rules.lighting) Drawf.light(b.x, b.y, half * 4f, c, 0.7f * Math.min(1f, amount));
        float force = Math.min(1f, amount);
        Grit.ripple(b.x, b.y, half, half + 24f, 3.5f, 34f, Grit.zDust, 0.86f, 0.82f, 0.74f, 0.7f * force);
        Grit.ripple(b.x, b.y, half * 0.6f, half + 38f, 1.8f, 50f, Grit.zDust, 0.8f, 0.76f, 0.7f, 0.45f * force);
        if(Industry.ppu < 1.2f) return;

        int dust = Industry.count(14 + size * 3, amount);
        for(int i = 0; i < dust; i++){
            float ang = i * 360f / dust + Mathf.range(9f);
            Grit.dust(b.x + Mathf.cosDeg(ang) * half, b.y + Mathf.sinDeg(ang) * half, ang, Mathf.random(0.7f, 1.8f),
                2f, Mathf.random(5f, 9f), Mathf.random(50f, 90f),
                Mathf.lerp(c.r, 0.66f, 0.65f), Mathf.lerp(c.g, 0.62f, 0.65f), Mathf.lerp(c.b, 0.56f, 0.65f), 0.42f);
        }
        int chips = Industry.count(5 + size * 2, amount);
        for(int i = 0; i < chips; i++){
            float ang = Mathf.random(360f);
            float r = Mathf.random(half * 0.7f);
            Grit.chip(b.x + Mathf.cosDeg(ang) * r, b.y + Mathf.sinDeg(ang) * r, ang, Mathf.random(0.4f, 1.3f),
                Mathf.random(1.3f, 2.4f), Mathf.random(0.6f, 1.3f), c, Mathf.random(0.7f, 1.05f));
        }
        int cracks = Industry.count(6, amount);
        for(int i = 0; i < cracks; i++){
            float ang = i * 360f / cracks + Mathf.range(16f);
            //от кромки квадрата, а не от круга: иначе начало трещины спрятано под корпусом по диагоналям
            float cos = Mathf.cosDeg(ang), sin = Mathf.sinDeg(ang);
            float edge = half / Math.max(Math.abs(cos), Math.abs(sin)) - 0.5f;
            Grit.crack(b.x + cos * edge, b.y + sin * edge, ang, Mathf.random(6f, 9f + size), Mathf.random(170f, 240f), 1f, 0.55f, 0.2f);
        }
        //пар из углов
        int steam = Industry.count(2, amount);
        for(int k = 0; k < 4; k++){
            float ang = 45f + k * 90f;
            for(int i = 0; i < steam; i++){
                Grit.Grain p = Grit.smoke(b.x + Mathf.cosDeg(ang) * half, b.y + Mathf.sinDeg(ang) * half, 1.2f, Mathf.random(4f, 6f),
                    Mathf.random(0.05f, 0.2f), Mathf.random(40f, 65f), 0.9f, 0.3f);
                Grit.velocity(p, ang + Mathf.range(14f), Mathf.random(0.3f, 0.9f));
                p.drag = 0.04f;
            }
        }
        int sparks = Industry.count(8 + size, amount);
        for(int i = 0; i < sparks; i++){
            float ang = Mathf.random(360f);
            Grit.spark(b.x + Mathf.cosDeg(ang) * half * 0.6f, b.y + Mathf.sinDeg(ang) * half * 0.6f, ang, Mathf.random(1.2f, 2.6f),
                Mathf.random(14f, 26f), 3.5f, 1f, 0.82f, 0.5f);
        }
    }

    static void beam(BeamDrill.BeamDrillBuild b, Industry.State s){
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.drills, time = Industry.time;
        float warm = Mathf.clamp(b.warmup);
        if(fresh) s.heat = warm > 0.5f ? 1f : 0f;
        if(dt > 0f) s.heat = Mathf.approach(s.heat, warm > 0.4f ? 1f : 0f, dt / (warm > 0.4f ? 90f : 220f));
        if(s.heat <= 0.01f) return;
        if(warm > 0.3f) Industry.active++;

        int size = b.block.size;
        Point2 dir = Geometry.d4(b.rotation);
        float back = b.rotation * 90f + 180f;
        TextureRegion soft = Puffs.soft();
        float power = Math.min(amount, 1.4f);

        for(int i = 0; i < size && i < b.facing.length; i++){
            Tile face = b.facing[i];
            if(face == null) continue;
            Item drop = face.wallDrop();
            if(drop == null) continue;
            Point2 p = b.lasers[i];
            //лучи заполняются в updateTile — на паузе сразу после постройки их ещё нет
            if(p == null) continue;
            float lx = face.worldx() - dir.x * Vars.tilesize / 2f, ly = face.worldy() - dir.y * Vars.tilesize / 2f;
            float sx = (p.x - dir.x / 2f) * Vars.tilesize, sy = (p.y - dir.y / 2f) * Vars.tilesize;
            float flick = 0.82f + 0.18f * Mathf.sin(time / 2.1f + i * 2f + b.id);

            //пятно прожига на стене: после остановки ещё краснеет и гаснет
            Draw.z(Layer.power - 0.6f);
            Draw.blend(Blending.additive);
            Draw.color(1f, 0.18f + 0.3f * warm, 0.06f, Math.min(1f, 0.45f * s.heat * power * flick));
            Draw.rect(soft, lx, ly, 8f, 8f);
            if(warm > 0.05f){
                Draw.color(1f, 0.85f, 0.55f, Math.min(1f, 0.55f * warm * power * flick));
                Draw.rect(soft, lx, ly, 3.2f, 3.2f);
            }
            Draw.blend();

            //порода по лучу — от стены к буру
            float len = Mathf.dst(sx, sy, lx, ly);
            if(warm > 0.05f && len > 5f){
                Color c = oreColor(drop);
                float speed = 26f;
                int grains = Math.max(2, (int)(len / 8f));
                for(int j = 0; j < grains; j++){
                    float t = (time * 0.9f / len * (speed / 26f) + (float)j / grains + i * 0.31f) % 1f;
                    float px = Mathf.lerp(lx, sx, t), py = Mathf.lerp(ly, sy, t);
                    float wob = Mathf.sin(time / 5f + j * 2.7f + i) * 1.1f;
                    px += -dir.y * wob;
                    py += dir.x * wob;
                    float k = Mathf.sin(t * Mathf.PI);
                    Draw.color(c.r * 0.35f, c.g * 0.35f, c.b * 0.35f, Math.min(1f, warm * power * k * 1.6f));
                    Fill.square(px, py, 1.15f, time * 5f + j * 40f);
                    Draw.color(c.r, c.g, c.b, Math.min(1f, warm * power * k * 1.6f));
                    Fill.square(px, py, 0.8f, time * 5f + j * 40f);
                }
            }

            if(dt <= 0f || Industry.ppu < 1.2f || warm < 0.3f) continue;
            if(Industry.chance(0.09f * warm, amount)){
                Grit.spark(lx, ly, back + Mathf.range(75f), Mathf.random(0.6f, 1.8f), Mathf.random(10f, 24f),
                    Mathf.random(2f, 3.5f), 1f, Mathf.random(0.6f, 0.88f), 0.35f);
            }
            if(Industry.chance(0.012f * warm, amount)){
                Grit.molten(lx, ly, back + Mathf.range(60f), Mathf.random(0.2f, 0.45f), Mathf.random(0.3f, 0.8f), Mathf.random(0.5f, 0.75f), Mathf.random(60f, 100f));
            }
            if(Industry.chance(0.018f * warm, amount)){
                Grit.chip(lx, ly, back + Mathf.range(65f), Mathf.random(0.25f, 0.6f), Mathf.random(0.5f, 1f), Mathf.random(0.55f, 0.95f), oreColor(drop), Mathf.random(0.75f, 1.05f));
            }
            if(Industry.chance(0.012f * warm, amount)){
                Grit.smoke(lx, ly, 1f, Mathf.random(3.5f, 5f), Mathf.random(0.08f, 0.16f), Mathf.random(70f, 110f), 0.55f, 0.28f);
            }
        }
        Draw.blend();
    }

    static void crusher(WallCrafter.WallCrafterBuild b, Industry.State s){
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.drills;
        boolean working = b.lastEfficiency > 0f && b.warmup > 0.05f;
        if(fresh) s.spoil = working ? 1f : 0f;
        if(dt > 0f) s.spoil = Mathf.approach(s.spoil, working ? 1f : 0f, dt / (working ? 1200f : 3600f));
        if(!working && s.spoil <= 0.02f) return;
        if(working) Industry.active++;

        int size = b.block.size;
        float half = size * Vars.tilesize / 2f;
        Point2 dir = Geometry.d4(b.rotation);
        float fx = b.x + dir.x * half, fy = b.y + dir.y * half;
        float back = b.rotation * 90f + 180f;
        float warm = Mathf.clamp(b.warmup);

        for(int i = 0; i < size; i++){
            float off = (i - (size - 1) / 2f) * Vars.tilesize;
            float cx = fx - dir.y * off, cy = fy + dir.x * off;
            Tile wall = Vars.world.tileWorld(cx + dir.x * Vars.tilesize / 2f, cy + dir.y * Vars.tilesize / 2f);
            if(wall == null || !wall.block().solid || wall.build != null) continue;
            Color c = tmp.set(wall.block().mapColor);

            //осыпь вдоль подножия стены: под дробилкой её не видно, по бокам — видно
            if(s.spoil > 0.02f && Industry.ppu >= 1.5f){
                rand.setSeed(b.id * 733L + i);
                Draw.z(zSpoil);
                int n = Math.round(14 * Math.min(amount, 1.5f));
                for(int k = 0; k < n; k++){
                    float side = rand.range(7f);
                    float depth = rand.random(1f) * rand.random(1f) * 6f;
                    float r = rand.random(0.4f, 1.1f), shade = rand.random(0.7f, 1.05f), rot = rand.random(90f);
                    float appear = Mathf.clamp(s.spoil * n - k);
                    if(appear <= 0f) continue;
                    Draw.color(Math.min(1f, c.r * shade), Math.min(1f, c.g * shade), Math.min(1f, c.b * shade), appear);
                    Fill.square(cx - dir.y * side - dir.x * depth, cy + dir.x * side - dir.y * depth, r, rot);
                }
            }

            if(!working || dt <= 0f || Industry.ppu < 1.2f) continue;
            if(Industry.chance(0.035f * warm, amount)){
                Grit.chip(cx + Mathf.range(2.5f), cy + Mathf.range(2.5f), back + (Mathf.randomBoolean() ? 75f : -75f) + Mathf.range(20f),
                    Mathf.random(0.3f, 0.75f), Mathf.random(0.6f, 1.2f), Mathf.random(0.55f, 1.05f), c, Mathf.random(0.75f, 1.05f));
            }
            if(Industry.chance(0.04f * warm, amount)){
                Grit.dust(cx + Mathf.range(3f), cy + Mathf.range(3f), back + Mathf.range(100f), Mathf.random(0.15f, 0.4f), 1.5f,
                    Mathf.random(4f, 6.5f), Mathf.random(45f, 80f), Mathf.lerp(c.r, 1f, 0.2f), Mathf.lerp(c.g, 1f, 0.2f), Mathf.lerp(c.b, 1f, 0.2f), 0.4f);
            }
            if(Industry.chance(0.012f * warm, amount)){
                Grit.spark(cx, cy, back + Mathf.range(80f), Mathf.random(0.6f, 1.4f), Mathf.random(10f, 18f), 2.4f, 1f, 0.85f, 0.55f);
            }
        }
    }
}
