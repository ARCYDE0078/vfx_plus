package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.struct.ObjectMap;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.world.Block;
import mindustry.world.blocks.heat.HeatConductor;
import mindustry.world.blocks.heat.HeatProducer;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.Separator;

/**
 * Заводы (всё, что не плавильня) и нагреватели. У каждого рода работы свой вид: пресс бьёт, смеситель припорашивает пол,
 * криосмеситель стелет туман, споровые сыплют споры, центрифуги разбрасывают капли, дробилка пылит песком, фазовые тянут
 * нити, электролизёр выдыхает газы, камера окисления греет боком и выдыхает окись, газовые тянут или выпускают газ, нагреватели греют
 * воздух. Род определяется по тому, что блок делает (выход, расход, класс), а не по имени — так ловятся и модовые.
 */
final class PlantFx{
    static final int PRESS = 0, MIXER = 1, CRYO = 2, SPORES = 3, CENTRIFUGE = 4, GRINDER = 5, WEAVE = 6,
        SPLIT = 7, OXIDIZE = 8, VAPOR = 9, HEATER = 10;
    static final float zOver = Layer.blockOver + 0.55f;
    static final float zFloor = Layer.blockUnder + 0.3f;

    static final class Kind{
        int type;
        /** Цвет того, что летит; второй — для второго газа и искр электролизёра. */
        final Color color = new Color(), color2 = new Color();
        /** Споры выращивает (культиватор), а не давит. */
        boolean grows;
    }

    static final Kind none = new Kind();
    static final ObjectMap<Block, Kind> kinds = new ObjectMap<>();
    static final Color tmp = new Color();

    private PlantFx(){}

    static Kind kind(Block block){
        Kind k = kinds.get(block);
        if(k == null){
            k = make(block);
            kinds.put(block, k);
        }
        return k == none ? null : k;
    }

    static Kind make(Block block){
        Kind k = new Kind();
        if(block instanceof HeatConductor){
            k.type = HEATER;
            return k;
        }
        if(block instanceof Separator){
            k.type = CENTRIFUGE;
            k.color.set(Liquids.slag.color);
            return k;
        }
        if(!(block instanceof GenericCrafter c)) return none;

        Item item = c.outputItems != null && c.outputItems.length > 0 ? c.outputItems[0].item : null;
        Liquid liquid = c.outputLiquids != null && c.outputLiquids.length > 0 ? c.outputLiquids[0].liquid : null;

        if(liquid != null && liquid.gas && c.outputLiquids.length > 1){
            k.type = SPLIT;
            k.color.set(liquid.color);
            k.color2.set(c.outputLiquids[1].liquid.color);
        }else if(item == Items.oxide){
            k.type = OXIDIZE;
            k.color.set(item.color);
        }else if(block instanceof HeatProducer){
            k.type = HEATER;
        }else if(liquid == Liquids.cryofluid){
            k.type = CRYO;
            k.color.set(0.82f, 0.93f, 1f, 1f);
        }else if(item == Items.sporePod){
            k.type = SPORES;
            k.grows = true;
        }else if(liquid == Liquids.oil && block.consumesItem(Items.sporePod)){
            k.type = SPORES;
        }else if(item == Items.graphite){
            k.type = PRESS;
            k.color.set(0.46f, 0.48f, 0.56f, 1f);
        }else if(item == Items.plastanium){
            k.type = PRESS;
            k.color.set(0.66f, 0.74f, 0.4f, 1f);
        }else if(item == Items.pyratite || item == Items.blastCompound){
            k.type = MIXER;
            k.color.set(item.color);
        }else if(item == Items.coal){
            k.type = CENTRIFUGE;
            k.color.set(0.22f, 0.21f, 0.22f, 1f);
        }else if(liquid == Liquids.gallium){
            k.type = CENTRIFUGE;
            k.color.set(Liquids.slag.color);
        }else if(item == Items.sand || c.craftEffect == Fx.pulverize){
            k.type = GRINDER;
            k.color.set(item != null ? item.color : Color.lightGray);
        }else if(item == Items.phaseFabric){
            k.type = WEAVE;
            k.color.set(item.color);
        }else if(c.craftEffect == Fx.pulverizeMedium && item != null){
            k.type = PRESS;
            k.color.set(item.color);
        }else if(liquid != null && liquid.gas){
            k.type = VAPOR;
            k.color.set(liquid.color);
            //азот не выпускают, а собирают из воздуха
            k.grows = liquid == Liquids.nitrogen;
        }else{
            return none;
        }
        return k;
    }

    /** Накал нагревателя или теплопровода, 0…1. */
    static float heat(Building b){
        if(b instanceof HeatProducer.HeatProducerBuild p) return Mathf.clamp(p.heat / Math.max(((HeatProducer)p.block).heatOutput, 0.01f));
        if(b instanceof HeatConductor.HeatConductorBuild c) return Mathf.clamp(c.heat / 8f);
        return 0f;
    }

    static void visit(Building b, Kind k, Industry.State s){
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.plants;
        float warm = k.type == HEATER || k.type == OXIDIZE ? heat(b) : Mathf.clamp(b.warmup());
        if(fresh){
            s.heat = warm;
            s.progress = b.progress();
            s.cool = 0f;
        }
        if(dt > 0f){
            s.heat = Mathf.approach(s.heat, warm, (warm > s.heat ? 0.03f : 0.008f) * dt);
            s.cool = Math.max(0f, s.cool - dt);
            //прогресс перескочил через единицу — цикл закончен (у быстрых — не чаще раза в полсекунды)
            if(!fresh && k.type != HEATER && b.progress() < s.progress - 0.5f && warm > 0.1f && s.cool <= 0f){
                s.cool = 30f;
                if(Industry.ppu >= 1.2f) cycle(b, k, amount);
            }
            s.progress = b.progress();
        }
        //налёт остаётся и после остановки, поэтому раньше выхода по накалу
        if(k.type == MIXER) dusting(b, k, s, warm, fresh, amount);
        if(s.heat < 0.01f) return;
        Industry.active++;

        float size = b.block.size * Vars.tilesize, half = size / 2f;
        float a = s.heat * Math.min(amount, 1f);
        float time = Industry.time;
        switch(k.type){
            case PRESS -> press(b, k, s, amount, half);
            case MIXER -> motes(b, k, s, amount, half);
            case CRYO -> frost(b, k, s, amount, a, half);
            case SPORES -> spores(b, k, s, amount, a, half);
            case CENTRIFUGE -> centrifuge(b, k, s, amount, a, half);
            case GRINDER -> grinder(b, k, s, amount, half);
            case WEAVE -> weave(b, k, a, time, half);
            case SPLIT -> split(b, k, s, amount, a, half);
            case OXIDIZE -> oxidize(b, a, half);
            case VAPOR -> vapor(b, k, s, amount, a, half);
            case HEATER -> heater(b, s, amount, a, half);
            default -> {}
        }
        Draw.blend();
    }

    /** Разовый выброс в конце цикла. */
    static void cycle(Building b, Kind k, float amount){
        int size = b.block.size;
        float half = size * Vars.tilesize / 2f;
        Color c = k.color;
        if(k.type == PRESS){
            //удар: по полу расходится кольцо клубов пыли, из-под стенок летит крошка
            float r = Mathf.lerp(c.r, 1f, 0.45f), g = Mathf.lerp(c.g, 1f, 0.45f), bl = Mathf.lerp(c.b, 1f, 0.45f);
            Grit.ripple(b.x, b.y, half * 0.9f, half * 2f, 2.4f, 20f, Grit.zDust, r, g, bl, 0.2f);
            int puffs = Industry.count(8 + size * 5, amount);
            float turn = Mathf.random(360f);
            for(int i = 0; i < puffs; i++){
                float ang = turn + i * 360f / puffs;
                //стартуют с периметра квадратного блока, а не с круга — иначе из углов ничего не выходит
                float edge = half / Math.max(Math.abs(Mathf.cosDeg(ang)), Math.abs(Mathf.sinDeg(ang)));
                Grit.dust(b.x + Mathf.cosDeg(ang) * edge * 0.95f, b.y + Mathf.sinDeg(ang) * edge * 0.95f, ang + Mathf.range(6f),
                    Mathf.random(0.6f, 0.85f), 1.6f, Mathf.random(3.6f, 5.4f), Mathf.random(32f, 46f), r, g, bl, 0.8f);
            }
            int crumbs = Industry.count(size, amount);
            for(int i = 0; i < crumbs; i++){
                float ang = Mathf.random(360f);
                Grit.chip(b.x + Mathf.cosDeg(ang) * half, b.y + Mathf.sinDeg(ang) * half, ang + Mathf.range(25f),
                    Mathf.random(0.4f, 0.9f), Mathf.random(0.4f, 1f), Mathf.random(0.4f, 0.65f), c, Mathf.random(0.75f, 1.1f));
            }
        }else if(k.type == OXIDIZE){
            //короткий выдох окисной пыли из-под крышки
            int puffs = Industry.count(5 + size * 3, amount);
            float turn = Mathf.random(360f);
            for(int i = 0; i < puffs; i++){
                float ang = turn + i * 360f / puffs + Mathf.range(28f);
                Grit.dust(b.x + Mathf.cosDeg(ang) * half * 0.55f, b.y + Mathf.sinDeg(ang) * half * 0.55f, ang,
                    Mathf.random(0.4f, 1.15f), 2.5f, Mathf.random(5f, 8.5f), Mathf.random(38f, 70f), c.r, c.g, c.b, 0.95f);
            }
            int motes = Industry.count(size, amount);
            for(int i = 0; i < motes; i++){
                Grit.mote(b.x + Mathf.range(half * 0.7f), b.y + Mathf.range(half * 0.7f), Mathf.random(0.05f, 0.12f),
                    Mathf.random(50f, 90f), Mathf.random(0.45f, 0.7f), c.r, c.g, c.b);
            }
        }else if(k.type == SPORES && !k.grows){
            int drops = Industry.count(3 + size * 2, amount);
            for(int i = 0; i < drops; i++){
                Grit.spray(b.x + Mathf.range(half * 0.6f), b.y + Mathf.range(half * 0.6f), Mathf.random(360f),
                    Mathf.random(0.3f, 0.8f), Mathf.random(0.6f, 1.3f), Mathf.random(0.45f, 0.8f), 0.2f, 0.17f, 0.22f);
            }
        }else if(k.type == WEAVE){
            Grit.glow(b.x, b.y, half * 0.3f, half * 1.1f, 20f, c.r, c.g, c.b, 0.4f);
            int sparks = Industry.count(4 + size, amount);
            for(int i = 0; i < sparks; i++){
                Grit.spark(b.x, b.y, Mathf.random(360f), Mathf.random(0.6f, 1.4f), Mathf.random(12f, 24f),
                    Mathf.random(2f, 3.5f), c.r, c.g, c.b);
            }
        }
    }

    /** Пресс между ударами стравливает давление из боков. */
    static void press(Building b, Kind k, Industry.State s, float amount, float half){
        if(Industry.ppu < 1.2f || !Industry.chance(0.03f * s.heat, amount)) return;
        float side = Mathf.random(3) * 90f;
        float x = b.x + Mathf.cosDeg(side) * half * 0.85f, y = b.y + Mathf.sinDeg(side) * half * 0.85f;
        Grit.dust(x, y, side + Mathf.range(10f), Mathf.random(0.45f, 0.8f), 0.8f, Mathf.random(2.5f, 4f),
            Mathf.random(30f, 45f), k.color.r, k.color.g, k.color.b, 0.4f);
    }

    /** Крышка смесителя чистая, а пол вокруг понемногу припорашивает порошком своего цвета. */
    static void dusting(Building b, Kind k, Industry.State s, float warm, boolean fresh, float amount){
        boolean working = warm > 0.1f;
        if(fresh) s.spoil = working ? 1f : 0f;
        else if(Industry.dt > 0f) s.spoil = Mathf.approach(s.spoil, working ? 1f : 0f, Industry.dt / (working ? 1200f : 3600f));
        //та же картинка со сдвигом вниз и в тень — без неё порошок сливается со светлым металлом
        tmp.set(k.color).mul(0.3f, 0.26f, 0.26f, 1f);
        float alpha = s.spoil * Math.min(amount, 1f);
        Stains.powder(b.x + 0.4f, b.y - 0.4f, b.block.size, b.id, tmp, alpha * 0.5f);
        tmp.set(k.color);
        Stains.powder(b.x, b.y, b.block.size, b.id, tmp, alpha);
    }

    /** Изредка от налёта поднимается пылинка. */
    static void motes(Building b, Kind k, Industry.State s, float amount, float half){
        if(Industry.ppu < 1.2f || !Industry.chance(0.035f * s.heat, amount)) return;
        int side = Mathf.random(3);
        float along = Mathf.range(half), out = half + Mathf.random(0.5f, 4f);
        float x = side == 0 ? out : side == 2 ? -out : along, y = side == 1 ? out : side == 3 ? -out : along;
        Color c = k.color;
        Grit.mote(b.x + x, b.y + y, Mathf.random(0.03f, 0.08f), Mathf.random(60f, 110f), Mathf.random(0.45f, 0.75f), c.r, c.g, c.b);
    }

    /** Морозный туман расползается по полу, на крышке поблёскивает иней. */
    static void frost(Building b, Kind k, Industry.State s, float amount, float a, float half){
        float time = Industry.time;
        Draw.z(zFloor);
        Draw.color(0.72f, 0.9f, 1f, 0.3f * a * (0.9f + 0.1f * Mathf.sin(time / 23f + b.id)));
        Draw.rect(Puffs.soft(), b.x, b.y, half * 5.4f, half * 5.4f);
        Draw.z(zOver);
        Draw.blend(Blending.additive);
        for(int i = 0; i < 4; i++){
            float t = time / 46f + i * 0.27f + b.id * 0.07f;
            float glow = Mathf.sin(t % 1f * Mathf.PI);
            long seed = (long)t * 31L + i * 977L + b.id;
            float x = b.x + Mathf.randomSeedRange(seed, half * 0.75f), y = b.y + Mathf.randomSeedRange(seed + 1, half * 0.75f);
            float len = 1.6f * glow, w = 0.24f * glow;
            Draw.color(0.75f, 0.9f, 1f, 0.75f * a * glow);
            Fill.tri(x - len, y, x, y + w, x, y - w);
            Fill.tri(x + len, y, x, y + w, x, y - w);
            Fill.tri(x, y - len, x - w, y, x + w, y);
            Fill.tri(x, y + len, x - w, y, x + w, y);
        }
        Draw.blend();
        if(Industry.ppu < 1.2f || !Industry.chance(0.08f * s.heat * b.block.size, amount)) return;
        float ang = Mathf.random(360f);
        Grit.dust(b.x + Mathf.cosDeg(ang) * half, b.y + Mathf.sinDeg(ang) * half, ang + Mathf.range(35f),
            Mathf.random(0.25f, 0.55f), 2f, Mathf.random(7f, 11f), Mathf.random(110f, 170f),
            k.color.r, k.color.g, k.color.b, 0.46f).drag = 0.022f;
    }

    static void spores(Building b, Kind k, Industry.State s, float amount, float a, float half){
        if(k.grows){
            Draw.z(zFloor);
            Draw.color(0.55f, 0.35f, 0.75f, 0.2f * a);
            Draw.rect(Puffs.soft(), b.x, b.y, half * 4.8f, half * 4.8f);
        }
        if(Industry.ppu < 1.2f) return;
        if(Industry.chance((k.grows ? 0.13f : 0.04f) * s.heat, amount)){
            Grit.mote(b.x + Mathf.range(half * 0.7f), b.y + Mathf.range(half * 0.7f), Mathf.random(0.05f, 0.14f),
                Mathf.random(90f, 160f), Mathf.random(0.6f, 0.95f), 0.78f, 0.55f, 1f);
        }
        if(!k.grows && Industry.chance(0.07f * s.heat, amount)){
            Grit.spray(b.x + Mathf.range(half * 0.7f), b.y + Mathf.range(half * 0.7f), Mathf.random(360f),
                Mathf.random(0.2f, 0.5f), Mathf.random(0.5f, 1f), Mathf.random(0.4f, 0.65f), 0.2f, 0.17f, 0.22f);
        }
    }

    /** Барабан крутится: смазанные дуги и то, что срывается по касательной. */
    static void centrifuge(Building b, Kind k, Industry.State s, float amount, float a, float half){
        Color c = k.color;
        float spin = Industry.time * 9f + b.id * 40f;
        boolean dry = c.r < 0.4f;
        Draw.z(zOver);
        Lines.stroke(0.9f);
        Draw.color(Mathf.lerp(c.r, 1f, 0.4f), Mathf.lerp(c.g, 1f, 0.4f), Mathf.lerp(c.b, 1f, 0.4f), 0.4f * a);
        for(int i = 0; i < 3; i++) Lines.arc(b.x, b.y, half * 0.62f, 0.14f, spin + i * 120f);
        if(Industry.ppu < 1.2f || !Industry.chance(0.11f * s.heat * b.block.size, amount)) return;
        float th = spin + Mathf.random(360f);
        float x = b.x + Mathf.cosDeg(th) * half * 0.7f, y = b.y + Mathf.sinDeg(th) * half * 0.7f;
        if(dry){
            Grit.dust(x, y, th + 80f, Mathf.random(0.6f, 1.2f), 0.8f, Mathf.random(2.5f, 4f), Mathf.random(30f, 50f),
                c.r, c.g, c.b, 0.6f);
        }else{
            Grit.spray(x, y, th + 75f, Mathf.random(0.35f, 0.75f), Mathf.random(0.25f, 0.55f), Mathf.random(0.45f, 0.75f),
                c.r, c.g, c.b);
        }
    }

    static void grinder(Building b, Kind k, Industry.State s, float amount, float half){
        if(Industry.ppu < 1.2f) return;
        Color c = k.color;
        if(Industry.chance(0.22f * s.heat * b.block.size, amount)){
            float shade = Mathf.random(0.8f, 1.1f);
            Grit.spray(b.x + Mathf.range(half * 0.4f), b.y + Mathf.range(half * 0.4f), Mathf.random(360f),
                Mathf.random(0.4f, 0.9f), Mathf.random(0.4f, 1.1f), Mathf.random(0.35f, 0.6f),
                c.r * shade, c.g * shade, c.b * shade);
        }
        if(Industry.chance(0.05f * s.heat, amount)){
            Grit.dust(b.x + Mathf.range(half * 0.5f), b.y + Mathf.range(half * 0.5f), Mathf.random(360f),
                Mathf.random(0.15f, 0.4f), 1.2f, Mathf.random(4f, 6f), Mathf.random(45f, 70f), c.r, c.g, c.b, 0.42f);
        }
    }

    /** Нити от углов к середине, по каждой бежит огонёк. */
    static void weave(Building b, Kind k, float a, float time, float half){
        Color c = k.color;
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        TextureRegion soft = Puffs.soft();
        Draw.color(c.r, c.g, c.b, 0.09f * a);
        Draw.rect(soft, b.x, b.y, half * 1.7f, half * 1.7f);
        for(int i = 0; i < 4; i++){
            float x = b.x + (i == 0 || i == 3 ? half : -half) * 0.72f, y = b.y + (i < 2 ? half : -half) * 0.72f;
            float pulse = 0.5f + 0.5f * Mathf.sin(time / 7f + i * 1.7f + b.id);
            tmp.set(c).lerp(1f, 0.55f, 0.75f, 1f, i % 2 * 0.55f);
            Lines.stroke(0.7f);
            Draw.color(tmp.r, tmp.g, tmp.b, 0.26f * a * (0.4f + 0.6f * pulse));
            Lines.line(x, y, b.x, b.y);
            float t = (time / 26f + i * 0.25f + b.id * 0.07f) % 1f;
            Draw.color(1f, 0.95f, 0.85f, 0.7f * a * Mathf.sin(t * Mathf.PI));
            Fill.circle(Mathf.lerp(x, b.x, t), Mathf.lerp(y, b.y, t), 0.55f);
        }
    }

    /** Два газа выходят из двух боков — туда же, куда блок их отдаёт. */
    static void split(Building b, Kind k, Industry.State s, float amount, float a, float half){
        GenericCrafter c = (GenericCrafter)b.block;
        if(Industry.ppu >= 1.2f){
            for(int i = 0; i < 2; i++){
                if(!Industry.chance(0.11f * s.heat, amount)) continue;
                int[] dirs = c.liquidOutputDirections;
                int dir = i < dirs.length && dirs[i] >= 0 ? dirs[i] : 1 + i * 2;
                float ang = (dir + b.rotation) % 4 * 90f, off = Mathf.range(half * 0.4f);
                Color col = i == 0 ? k.color : k.color2;
                Grit.dust(b.x + Mathf.cosDeg(ang) * half - Mathf.sinDeg(ang) * off, b.y + Mathf.sinDeg(ang) * half + Mathf.cosDeg(ang) * off,
                    ang + Mathf.range(14f), Mathf.random(0.45f, 0.9f), 1.2f, Mathf.random(4.5f, 7f), Mathf.random(50f, 80f),
                    col.r, col.g, col.b, 0.65f);
            }
        }
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        SmelterFx.arcs(k.color2, b.x, b.y, half * 0.28f, a * 0.7f, Industry.time, b.id);
    }

    /** Тепло выходит одним боком: он светится по накалу, перед ним дрожит воздух. */
    static void oxidize(Building b, float a, float half){
        float angle = b.rotation * 90f, dx = Mathf.cosDeg(angle), dy = Mathf.sinDeg(angle);
        float flick = 0.86f + 0.14f * Mathf.sin(Industry.time / 14f + b.id);
        TextureRegion soft = Puffs.soft();
        Draw.blend(Blending.additive);
        //на полу перед стенкой
        Draw.z(zFloor);
        Draw.color(1f, 0.4f, 0.14f, 0.34f * a * flick);
        Draw.rect(soft, b.x + dx * (half + 3f), b.y + dy * (half + 3f), half * 1.5f, half * 2.5f, angle);
        //на самой стенке
        Draw.z(zOver);
        Draw.color(1f, 0.46f, 0.18f, 0.36f * a * flick);
        Draw.rect(soft, b.x + dx * half * 0.85f, b.y + dy * half * 0.85f, half * 0.9f, half * 2.2f, angle);
        Draw.color(1f, 0.72f, 0.4f, 0.22f * a * flick);
        Draw.rect(soft, b.x + dx * half * 0.95f, b.y + dy * half * 0.95f, half * 0.4f, half * 1.6f, angle);
        if(Industry.ppu > 1.5f) Haze.add(b.x + dx * (half + 4f), b.y + dy * (half + 4f), half * 0.95f, a, b.id % 100);
    }

    /** Азот втягивается чёрточками из воздуха; прочие газы стелются от блока. */
    static void vapor(Building b, Kind k, Industry.State s, float amount, float a, float half){
        Color c = k.color;
        if(k.grows){
            if(Industry.ppu < 1.2f) return;
            Draw.z(zOver);
            Lines.stroke(0.6f);
            for(int i = 0; i < 12; i++){
                float phase = (Industry.time / 45f + i * 0.618f + b.id * 0.1f) % 1f;
                float ang = i * 30f + b.id * 7f, r = half * (1.7f - phase);
                Draw.color(c.r, c.g, c.b, Mathf.sin(phase * Mathf.PI) * 0.75f * a);
                Lines.lineAngle(b.x + Mathf.cosDeg(ang) * r, b.y + Mathf.sinDeg(ang) * r, ang + 180f, 1.5f + 3f * phase);
            }
        }else if(Industry.ppu >= 1.2f && Industry.chance(0.08f * s.heat, amount)){
            float ang = Mathf.random(360f);
            Grit.dust(b.x + Mathf.cosDeg(ang) * half * 0.8f, b.y + Mathf.sinDeg(ang) * half * 0.8f, ang + Mathf.range(25f),
                Mathf.random(0.25f, 0.6f), 2f, Mathf.random(6f, 9f), Mathf.random(100f, 150f), c.r, c.g, c.b, 0.46f).drag = 0.025f;
        }
    }

    /** Нагреватель и теплопровод: тёплый отсвет по накалу, марево, редкие угольки. */
    static void heater(Building b, Industry.State s, float amount, float a, float half){
        float flick = 0.9f + 0.1f * Mathf.sin(Industry.time / 9f + b.id);
        TextureRegion soft = Puffs.soft();
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(1f, 0.42f, 0.16f, 0.07f * a * flick);
        Draw.rect(soft, b.x, b.y, half * 4f, half * 4f);
        Draw.color(1f, 0.5f, 0.2f, 0.12f * a * flick);
        Draw.rect(soft, b.x, b.y, half * 1.8f, half * 1.8f);
        if(Industry.ppu > 1.5f) Haze.add(b.x, b.y + half * 1.1f, half * 1.4f, a, b.id % 100);
        if(Industry.ppu >= 1.2f && Industry.chance(0.004f * s.heat * b.block.size, amount)){
            Grit.spark(b.x + Mathf.range(half * 0.6f), b.y + Mathf.range(half * 0.6f), Mathf.random(40f, 140f),
                Mathf.random(0.4f, 0.8f), Mathf.random(18f, 30f), 2f, 1f, 0.6f, 0.25f).layer = Grit.zSmoke;
        }
    }
}
