package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.struct.ObjectMap;
import mindustry.Vars;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.world.Block;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.HeatCrafter;
import mindustry.world.draw.DrawArcSmelt;
import mindustry.world.draw.DrawBlock;
import mindustry.world.draw.DrawCrucibleFlame;
import mindustry.world.draw.DrawFlame;
import mindustry.world.draw.DrawLiquidRegion;
import mindustry.world.draw.DrawMulti;

/**
 * Плавильни: отсвет огня на полу и на печи, марево, угольки и дым, вспышка с искрами и каплями при выдаче,
 * остывание после остановки. Плавильней считается GenericCrafter с огнём в отрисовщике (DrawFlame, дуга, тигель),
 * с выходом шлака или тепловой тигель со шлаком внутри — так ловятся и модовые.
 */
final class SmelterFx{
    static final int FLAME = 0, ARC = 1, CRUCIBLE = 2, MELT = 3;
    static final float zSpill = Layer.blockOver + 0.2f;
    static final float zHot = Layer.blockAdditive + 0.2f;

    static final class Kind{
        int type;
        /** Центр огня от центра постройки и его радиус. */
        float ox, oy, wr;
        /** Белёсая сердцевина и насыщенный край. */
        final Color core = new Color(), mid = new Color();
        boolean glints, arcs;
    }

    static final Kind none = new Kind();
    static final ObjectMap<Block, Kind> kinds = new ObjectMap<>();
    static final Rand rand = new Rand();
    static final Color tmp = new Color(), light = new Color();

    private SmelterFx(){}

    static Kind kind(Block block){
        Kind k = kinds.get(block);
        if(k == null){
            k = make(block);
            kinds.put(block, k);
        }
        return k == none ? null : k;
    }

    static Kind make(Block block){
        if(!(block instanceof GenericCrafter crafter)) return none;
        Kind k = new Kind();
        float size = block.size * Vars.tilesize;
        boolean slagOut = crafter.outputLiquid != null && crafter.outputLiquid.liquid == Liquids.slag;
        DrawBlock flame = find(crafter.drawer);

        if(flame instanceof DrawFlame f){
            k.type = FLAME;
            k.ox = f.flameX;
            k.oy = f.flameY;
            k.wr = f.flameRadius * 1.15f;
            colors(k, f.flameColor);
        }else if(flame instanceof DrawArcSmelt a){
            k.type = ARC;
            k.ox = a.x;
            k.oy = a.y;
            k.wr = size * 0.17f;
            colors(k, a.flameColor);
            k.arcs = true;
        }else if(flame instanceof DrawCrucibleFlame c){
            k.type = CRUCIBLE;
            k.ox = c.x;
            k.oy = c.y;
            k.wr = size * 0.17f;
            colors(k, c.flameColor);
        }else if(slagOut || (block instanceof HeatCrafter && flame instanceof DrawLiquidRegion)){
            k.type = MELT;
            k.wr = size * (block.size == 1 ? 0.26f : 0.15f);
            colors(k, Liquids.slag.color);
        }else{
            return none;
        }
        if(crafter.outputItem != null){
            k.glints = crafter.outputItem.item == Items.metaglass;
            k.arcs |= crafter.outputItem.item == Items.surgeAlloy;
        }
        return k;
    }

    static void colors(Kind k, Color flame){
        k.core.set(flame).lerp(Color.white, 0.08f);
        k.mid.set(Math.min(1f, flame.r * 1.02f), flame.g * 0.54f, flame.b * 0.28f, 1f);
    }

    /** Первый «огненный» отрисовщик; шлак в жидкостном слое — тоже (для тепловых тиглей). */
    static DrawBlock find(DrawBlock d){
        if(d instanceof DrawFlame || d instanceof DrawArcSmelt || d instanceof DrawCrucibleFlame) return d;
        if(d instanceof DrawLiquidRegion r && r.drawLiquid == Liquids.slag) return d;
        if(d instanceof DrawMulti multi){
            for(DrawBlock child : multi.drawers){
                DrawBlock found = find(child);
                if(found != null) return found;
            }
        }
        return null;
    }

    static void visit(GenericCrafter.GenericCrafterBuild b, Kind k, Industry.State s){
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.smelters;
        float warm = Mathf.clamp(b.warmup);
        if(fresh){
            s.heat = warm;
            s.progress = b.progress;
            s.flash = s.cool = 0f;
        }
        if(dt > 0f){
            //разгорается быстро, остывает секунды четыре
            s.heat = Mathf.approach(s.heat, warm, (warm > s.heat ? 0.03f : 0.004f) * dt);
            s.flash = Math.max(0f, s.flash - dt / 15f);
            s.cool = Math.max(0f, s.cool - dt);
            //прогресс перескочил через единицу — порция готова (у быстрых — не чаще раза в полсекунды)
            if(!fresh && b.progress < s.progress - 0.5f && warm > 0.1f && s.cool <= 0f){
                s.cool = 30f;
                burst(b, k, s, amount);
            }
            s.progress = b.progress;
        }
        if(s.heat < 0.01f && s.flash <= 0f) return;
        Industry.active++;

        float time = Industry.time;
        float size = b.block.size * Vars.tilesize;
        float cx = b.x + k.ox, cy = b.y + k.oy, wr = k.wr;
        float power = Math.min(amount, 1.5f);
        float flick = 0.86f + 0.09f * Mathf.sin(time / 4.3f + b.id) + 0.05f * Mathf.sin(time / 1.7f + b.id * 3f);
        float a = s.heat * power;
        //остывающая печь краснеет
        float cold = Mathf.clamp((s.heat - warm) * 2f);
        TextureRegion soft = Puffs.soft();

        //поверх самой печи ничего сплошного не рисуем: огонь там уже ванильный, добавляем только свет от него
        Draw.blend(Blending.additive);

        Draw.z(zSpill);
        color(k.mid, cold, 0.075f * a * flick);
        Draw.rect(soft, b.x, b.y, size * 2.2f, size * 2.2f);

        Draw.z(zHot);
        color(k.mid, cold, 0.11f * a * flick);
        Draw.rect(soft, cx, cy, wr * 3.6f, wr * 3.6f);

        if(s.flash > 0f){
            float f = s.flash * power;
            color(k.core, 0f, 0.13f * f);
            Draw.rect(soft, cx, cy, size * 1.2f, size * 1.2f);
        }

        if(k.glints) glints(cx, cy, wr, a, time, b.id);
        if(k.arcs && warm > 0.3f) arcs(k.core, cx, cy, wr, a, time, b.id);
        Draw.blend();

        if(k.type == MELT) bubbles(k, cx, cy, wr, a, time, b.id);

        if(Vars.state.rules.lighting){
            light.set(k.mid);
            if(k.type == MELT) Drawf.light(cx, cy, size * 2.4f, light, 0.5f * s.heat * Math.min(power, 1f));
            if(s.flash > 0f) Drawf.light(cx, cy, size * (1.5f + 2f * s.flash), k.core, 0.5f * s.flash * Math.min(power, 1f));
        }

        if(Industry.ppu > 1.5f){
            Haze.add(cx, cy + size * 0.55f, size * 0.48f, s.heat * Math.min(amount, 1f), b.id % 100);
        }

        if(dt <= 0f || Industry.ppu < 1.2f || warm < 0.2f) return;
        float half = size / 2f;
        //угольки из огня — ниже слоя свечения, иначе ореол раздувает их в жирные точки
        if(Industry.chance(0.012f * s.heat * b.block.size, amount)){
            Grit.spark(cx + Mathf.range(wr), cy + Mathf.range(wr), Mathf.random(40f, 140f), Mathf.random(0.45f, 0.9f),
                Mathf.random(18f, 30f), 2.4f, 1f, Mathf.random(0.6f, 0.85f), 0.25f).layer = Grit.zSmoke;
        }
        //столбик дыма
        if(k.type != MELT && Industry.chance(0.035f * s.heat, amount)){
            Grit.smoke(cx + Mathf.range(wr * 0.6f), cy + wr * 0.5f, 1.2f, half * 0.55f + 2f, Mathf.random(0.12f, 0.22f),
                Mathf.random(90f, 140f), k.type == ARC ? 0.72f : 0.5f, 0.26f);
        }
    }

    static void color(Color c, float cold, float alpha){
        Draw.color(c.r, c.g * (1f - cold * 0.55f), c.b * (1f - cold * 0.7f), Math.min(alpha, 1f));
    }

    /** Выдача порции: вспышка, сноп искр, капли расплава, клуб дыма. */
    static void burst(GenericCrafter.GenericCrafterBuild b, Kind k, Industry.State s, float amount){
        s.flash = 1f;
        if(Industry.ppu < 1.2f) return;
        float cx = b.x + k.ox, cy = b.y + k.oy, wr = k.wr;
        int size = b.block.size;
        int sparks = Industry.count(4 + size * 2, amount);
        for(int i = 0; i < sparks; i++){
            float ang = Mathf.random(360f);
            Grit.spark(cx + Mathf.cosDeg(ang) * wr * 0.7f, cy + Mathf.sinDeg(ang) * wr * 0.7f, ang + Mathf.range(20f),
                Mathf.random(0.6f, 1.2f + size * 0.3f), Mathf.random(14f, 30f), Mathf.random(2.2f, 4f),
                k.core.r, k.core.g, k.core.b * 0.8f);
        }
        int drops = Industry.count(1 + size * (k.type == MELT ? 2 : 1), amount);
        for(int i = 0; i < drops; i++){
            Grit.molten(cx, cy, Mathf.random(360f), Mathf.random(0.2f, 0.35f + size * 0.12f), Mathf.random(0.9f, 1.7f),
                Mathf.random(0.55f, 0.95f), Mathf.random(70f, 130f));
        }
        if(k.type != MELT){
            int puffs = Industry.count(size, amount);
            for(int i = 0; i < puffs; i++){
                Grit.smoke(cx + Mathf.range(wr), cy + Mathf.range(wr), 2f, 4f + size * 2f, Mathf.random(0.18f, 0.35f),
                    Mathf.random(60f, 100f), 0.62f, 0.3f);
            }
        }
    }

    /** Блики стекла у печи метастекла: короткие крестики вспыхивают то там, то тут. */
    static void glints(float cx, float cy, float wr, float a, float time, int id){
        Lines.stroke(0.6f);
        for(int i = 0; i < 3; i++){
            float t = time / 34f + i * 0.37f + id * 0.11f;
            float phase = t % 1f;
            rand.setSeed((long)t * 31L + i * 977L + id);
            float x = cx + rand.range(wr * 1.6f), y = cy + rand.range(wr * 1.6f);
            float k = Mathf.sin(phase * Mathf.PI);
            Draw.color(0.85f, 0.95f, 1f, 0.9f * a * k);
            float len = 2.4f * k;
            Lines.line(x - len, y, x + len, y);
            Lines.line(x, y - len, x, y + len);
        }
    }

    /** Электрические дуги поперёк огня: меняются каждые несколько тиков. */
    static void arcs(Color core, float cx, float cy, float wr, float a, float time, int id){
        long tick = (long)(time / 5f);
        for(int i = 0; i < 2; i++){
            rand.setSeed(tick * 7919L + id * 31L + i);
            if(rand.random(1f) > 0.55f) continue;
            float a0 = rand.random(360f), a1 = a0 + 120f + rand.random(120f);
            float x = cx + Mathf.cosDeg(a0) * wr * 1.5f, y = cy + Mathf.sinDeg(a0) * wr * 1.5f;
            float ex = cx + Mathf.cosDeg(a1) * wr * 1.5f, ey = cy + Mathf.sinDeg(a1) * wr * 1.5f;
            float px = x, py = y;
            //у крупных реакторов четыре колена выглядят прямыми палками
            int segs = Math.max(4, (int)(wr * 0.9f));
            float jag = Math.min(wr * 0.6f, 2.8f);
            for(int j = 1; j <= segs; j++){
                float t = j / (float)segs;
                float nx = Mathf.lerp(x, ex, t) + (j < segs ? rand.range(jag) : 0f);
                float ny = Mathf.lerp(y, ey, t) + (j < segs ? rand.range(jag) : 0f);
                Lines.stroke(1.5f);
                tmp.set(core).lerp(Color.white, 0.2f);
                Draw.color(tmp.r, tmp.g, tmp.b, 0.35f * a);
                Lines.line(px, py, nx, ny);
                Lines.stroke(0.5f);
                Draw.color(1f, 1f, 1f, 0.85f * a);
                Lines.line(px, py, nx, ny);
                px = nx;
                py = ny;
            }
        }
    }

    /** Пузыри в расплаве: надуваются и лопаются. */
    static void bubbles(Kind k, float cx, float cy, float wr, float a, float time, int id){
        for(int i = 0; i < 4; i++){
            float t = time / (40f + i * 9f) + i * 0.27f + id * 0.19f;
            float phase = t % 1f;
            rand.setSeed((long)t * 131L + i * 53L + id);
            float x = cx + rand.range(wr * 0.85f), y = cy + rand.range(wr * 0.85f);
            float r = 0.3f + wr * 0.32f * phase;
            if(phase < 0.9f){
                Draw.color(k.mid.r * 0.75f, k.mid.g * 0.6f, k.mid.b * 0.5f, Math.min(1f, 0.8f * a));
                Fill.circle(x, y, r);
                Draw.color(k.core.r, k.core.g, k.core.b, Math.min(1f, 0.9f * a));
                Fill.circle(x - r * 0.25f, y + r * 0.25f, r * 0.55f);
            }else{
                float pop = (phase - 0.9f) * 10f;
                Draw.color(k.core.r, k.core.g, k.core.b, Math.min(1f, (1f - pop) * a));
                Lines.stroke(0.6f);
                Lines.circle(x, y, r * (1f + pop));
            }
        }
    }
}
