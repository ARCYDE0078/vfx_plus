package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.struct.ObjectMap;
import mindustry.Vars;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.blocks.power.ConsumeGenerator;
import mindustry.world.blocks.power.HeaterGenerator;
import mindustry.world.blocks.power.ImpactReactor;
import mindustry.world.blocks.power.NuclearReactor;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.ThermalGenerator;
import mindustry.world.blocks.power.VariableReactor;

/**
 * Генераторы. Топливные дымят цветом того, что в них горит (те же цвета, что у дыма пожаров), тепловые и конденсаторы
 * парят, радиоизотопный светится, реакторы — каждый по-своему. Сила — по тому, сколько блок сейчас выдаёт.
 */
final class PowerFx{
    static final int BURN = 0, THERMAL = 1, STEAM = 2, RADIO = 3, NUCLEAR = 4, IMPACT = 5, FLUX = 6, NEOPLASM = 7;
    static final float zOver = Layer.blockOver + 0.55f;

    static final class Kind{
        int type;
        /** Топливный с водой — ещё и пар; с криожидкостью — холодный туман. */
        boolean water, cold;
    }

    static final Kind none = new Kind();
    static final ObjectMap<Block, Kind> kinds = new ObjectMap<>();
    static final Color tmp = new Color();

    private PowerFx(){}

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
        if(block instanceof NuclearReactor) k.type = NUCLEAR;
        else if(block instanceof ImpactReactor) k.type = IMPACT;
        else if(block instanceof VariableReactor) k.type = FLUX;
        else if(block instanceof HeaterGenerator) k.type = NEOPLASM;
        else if(block instanceof ThermalGenerator t) k.type = t.outputLiquid != null ? STEAM : THERMAL;
        else if(block instanceof ConsumeGenerator){
            //радиоизотопный берёт торий, но не уголь (топка берёт и то, и другое)
            if(block.consumesItem(Items.thorium) && !block.consumesItem(Items.coal)){
                k.type = RADIO;
            }else{
                k.type = BURN;
                k.water = block.consumesLiquid(Liquids.water);
                k.cold = block.consumesLiquid(Liquids.cryofluid);
            }
        }else{
            return none;
        }
        return k;
    }

    static void visit(PowerGenerator.GeneratorBuild b, Kind k, Industry.State s){
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.generators;
        float out = Mathf.clamp(b.productionEfficiency);
        //реакторы разгоняются долго и почти до конца ничего не выдают — их вид идёт по разгону
        if(k.type == IMPACT || k.type == FLUX) out = Mathf.clamp(b.warmup());
        if(fresh){
            s.heat = out;
            s.progress = b.generateTime;
            s.cool = 0f;
            s.fuel = null;
        }
        if(dt > 0f){
            s.heat = Mathf.approach(s.heat, out, (out > s.heat ? 0.02f : 0.006f) * dt);
            s.cool = Math.max(0f, s.cool - dt);
            //взята новая порция топлива — короткий выхлоп погуще
            if(!fresh && k.type == BURN && b.generateTime > s.progress + 0.5f && s.heat > 0.1f && s.cool <= 0f){
                s.cool = 40f;
                if(Industry.ppu >= 1.2f) cough(b, s, amount);
            }
            s.progress = b.generateTime;
        }
        if(k.type == BURN) remember(b, s);
        if(s.heat < 0.01f) return;
        Industry.active++;

        float half = b.block.size * Vars.tilesize / 2f;
        float a = s.heat * Math.min(amount, 1f);
        switch(k.type){
            case BURN -> burn(b, k, s, amount, a, half);
            case THERMAL -> thermal(b, s, amount, a, half);
            case STEAM -> plume(b, s, amount, half);
            case RADIO -> radio(b, s, amount, a, half);
            case NUCLEAR -> nuclear(b, s, amount, a, half);
            case IMPACT -> impact(b, s, a, half);
            case FLUX -> flux(b, s, amount, a, half);
            case NEOPLASM -> neoplasm(b, s, amount, a, half);
            default -> {}
        }
        Draw.blend();
    }

    /** Чем топится: жидкое топливо, иначе предмет в запасе; между порциями запас пуст — помним прошлое. */
    static void remember(Building b, Industry.State s){
        if(b.block.consumesLiquid(Liquids.arkycite)){
            s.fuel = FireSmoke.arkycite;
        }else if(b.items != null){
            Item item = b.items.first();
            if(item != null) s.fuel = FireSmoke.fuels.get(item, FireSmoke.generic);
        }
    }

    static FireSmoke.Fuel fuel(Industry.State s){
        return s.fuel != null ? s.fuel : FireSmoke.generic;
    }

    static void exhaust(Building b, Industry.State s, float half, float r1, float alpha){
        FireSmoke.Fuel f = fuel(s);
        float x = b.x + half * 0.4f + Mathf.range(1f), y = b.y + half * 0.4f + Mathf.range(1f);
        Grit.color(Grit.smoke(x, y, 1.2f + half * 0.15f, r1, Mathf.random(0.2f, 0.42f), Mathf.random(90f, 150f), 0.5f, alpha),
            f.r, f.g, f.b, Math.min(0.8f, alpha * f.alpha));
    }

    static void cough(Building b, Industry.State s, float amount){
        float half = b.block.size * Vars.tilesize / 2f;
        int puffs = Industry.count(1 + b.block.size, amount);
        for(int i = 0; i < puffs; i++) exhaust(b, s, half, half * 0.65f + 4.5f, 0.66f);
        for(int i = 0; i < puffs + 1; i++){
            Grit.spark(b.x + half * 0.4f, b.y + half * 0.4f, Mathf.random(30f, 150f), Mathf.random(0.5f, 1.2f),
                Mathf.random(16f, 28f), 2.4f, 1f, 0.7f, 0.3f).layer = Grit.zSmoke;
        }
    }

    static void burn(Building b, Kind k, Industry.State s, float amount, float a, float half){
        float time = Industry.time;
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(1f, 0.52f, 0.2f, 0.11f * a * (0.85f + 0.15f * Mathf.sin(time / 3.7f + b.id)));
        Draw.rect(Puffs.soft(), b.x, b.y, half * 3f, half * 3f);
        if(Industry.ppu < 1.2f) return;
        if(Industry.chance(0.08f * s.heat, amount)) exhaust(b, s, half, half * 0.55f + 3.5f, 0.56f);
        if(Industry.chance(0.006f * s.heat * b.block.size, amount)){
            Grit.spark(b.x + half * 0.4f, b.y + half * 0.4f, Mathf.random(40f, 140f), Mathf.random(0.4f, 0.9f),
                Mathf.random(18f, 30f), 2.2f, 1f, 0.65f, 0.25f).layer = Grit.zSmoke;
        }
        if(k.water && Industry.chance(0.07f * s.heat, amount)) steam(b.x - half * 0.45f, b.y + half * 0.3f, half * 0.5f + 3f, 0.3f);
        if(k.cold && Industry.chance(0.06f * s.heat, amount)){
            float ang = Mathf.random(360f);
            Grit.dust(b.x + Mathf.cosDeg(ang) * half, b.y + Mathf.sinDeg(ang) * half, ang, Mathf.random(0.2f, 0.45f), 1.5f,
                Mathf.random(5f, 8f), Mathf.random(90f, 130f), 0.78f, 0.92f, 1f, 0.3f);
        }
    }

    static void steam(float x, float y, float r1, float alpha){
        Grit.smoke(x + Mathf.range(1.5f), y + Mathf.range(1.5f), 1.5f, r1, Mathf.random(0.28f, 0.55f), Mathf.random(90f, 150f),
            0.9f, alpha);
    }

    static void thermal(Building b, Industry.State s, float amount, float a, float half){
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(1f, 0.45f, 0.18f, 0.09f * a);
        Draw.rect(Puffs.soft(), b.x, b.y, half * 3.2f, half * 3.2f);
        if(Industry.ppu > 1.5f) Haze.add(b.x, b.y + half * 0.8f, half * 1.1f, a, b.id % 100);
        if(Industry.ppu < 1.2f || !Industry.chance(0.08f * s.heat, amount)) return;
        float side = Mathf.randomBoolean() ? 1f : -1f;
        steam(b.x + side * half * 0.55f, b.y + side * half * 0.55f, half * 0.4f + 3f, 0.3f);
    }

    /** Паровой конденсатор: большой белый столб. */
    static void plume(Building b, Industry.State s, float amount, float half){
        if(Industry.ppu < 1.2f || !Industry.chance(0.13f * s.heat, amount)) return;
        steam(b.x + Mathf.range(half * 0.3f), b.y + Mathf.range(half * 0.3f), half * 0.7f + 4f, 0.32f);
    }

    static void radio(Building b, Industry.State s, float amount, float a, float half){
        Item item = b.items == null ? null : b.items.first();
        if(item != null) tmp.set(item.color);
        else tmp.set(Items.thorium.color);
        float pulse = 0.65f + 0.35f * Mathf.sin(Industry.time / 22f + b.id);
        TextureRegion soft = Puffs.soft();
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(tmp.r, tmp.g, tmp.b, 0.17f * a * pulse);
        Draw.rect(soft, b.x, b.y, half * 3.6f, half * 3.6f);
        Draw.color(tmp.r, tmp.g, tmp.b, 0.28f * a * pulse);
        Draw.rect(soft, b.x, b.y, half * 1.5f, half * 1.5f);
        if(Industry.ppu >= 1.2f && Industry.chance(0.025f * s.heat, amount)){
            Grit.mote(b.x + Mathf.range(half * 0.7f), b.y + Mathf.range(half * 0.7f), Mathf.random(0.06f, 0.15f),
                Mathf.random(60f, 110f), Mathf.random(0.35f, 0.6f), tmp.r, tmp.g, tmp.b);
        }
    }

    /** Ториевый: голубое свечение под крышкой и пар охлаждения из углов; перегрев — красное зарево и искры. */
    static void nuclear(PowerGenerator.GeneratorBuild b, Industry.State s, float amount, float a, float half){
        float danger = b instanceof NuclearReactor.NuclearReactorBuild r ? Mathf.clamp(r.heat) : 0f;
        float time = Industry.time;
        //выработка ториевого = доля топлива: и на трети загрузки свечение должно читаться
        a = Mathf.clamp(s.heat * 4f) * (0.45f + 0.55f * s.heat) * Math.min(amount, 1f);
        float pulse = 0.8f + 0.2f * Mathf.sin(time / 14f + b.id);
        TextureRegion soft = Puffs.soft();
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(0.35f, 0.65f, 1f, 0.4f * a * pulse);
        Draw.rect(soft, b.x, b.y, half * 1.7f, half * 1.7f);
        Draw.color(0.35f, 0.6f, 1f, 0.16f * a * pulse);
        Draw.rect(soft, b.x, b.y, half * 3.6f, half * 3.6f);
        if(danger > 0.1f){
            float blink = 0.6f + 0.4f * Mathf.sin(time / (9f - 6f * danger));
            Draw.color(1f, 0.22f, 0.08f, 0.55f * danger * blink);
            Draw.rect(soft, b.x, b.y, half * 3.2f, half * 3.2f);
        }
        if(Industry.ppu > 1.5f) Haze.add(b.x, b.y + half * 0.6f, half * 0.9f, a * (0.5f + 0.5f * danger), b.id % 100);
        if(Industry.ppu < 1.2f) return;
        if(Industry.chance(0.12f * s.heat, amount)){
            float sx = Mathf.randomBoolean() ? 1f : -1f, sy = Mathf.randomBoolean() ? 1f : -1f;
            steam(b.x + sx * half * 0.68f, b.y + sy * half * 0.68f, half * 0.3f + 3f, 0.27f);
        }
        if(Industry.chance(0.2f * danger, amount)){
            Grit.spark(b.x + Mathf.range(half * 0.6f), b.y + Mathf.range(half * 0.6f), Mathf.random(360f), Mathf.random(0.6f, 1.6f),
                Mathf.random(14f, 26f), 3f, 1f, 0.55f, 0.2f);
        }
    }

    static void impact(Building b, Industry.State s, float a, float half){
        tmp.set(1f, 0.72f, 0.36f, 1f);
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(tmp.r, tmp.g, tmp.b, 0.1f * a);
        Draw.rect(Puffs.soft(), b.x, b.y, half * 3.4f, half * 3.4f);
        if(s.heat > 0.3f) SmelterFx.arcs(tmp, b.x, b.y, half * 0.42f, a, Industry.time, b.id);
        if(Industry.ppu > 1.5f) Haze.add(b.x, b.y + half * 0.5f, half, a, b.id % 100);
        if(s.heat > 0.5f){
            //волна от реактора: счёт по времени, без частиц — на паузе замирает вместе со всем
            float phase = (Industry.time / 80f + b.id * 0.13f) % 1f;
            //гаснет быстро: дальняя тусклая кромка читалась бы кругом радиуса, а не волной
            float rad = half * (0.6f + 1.2f * phase), fade = (1f - phase) * (1f - phase) * Math.min(1f, phase * 6f) * a;
            Lines.stroke(4.5f);
            Draw.color(1f, 0.9f, 0.7f, 0.12f * fade);
            Lines.circle(b.x, b.y, rad);
            Lines.stroke(1.6f);
            Draw.color(1f, 0.9f, 0.7f, 0.3f * fade);
            Lines.circle(b.x, b.y, rad);
        }
    }

    static void flux(Building b, Industry.State s, float amount, float a, float half){
        tmp.set(0.62f, 0.85f, 1f, 1f);
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(tmp.r, tmp.g, tmp.b, 0.08f * a);
        Draw.rect(Puffs.soft(), b.x, b.y, half * 3f, half * 3f);
        SmelterFx.arcs(tmp, b.x, b.y, half * 0.45f, a, Industry.time, b.id);
        if(Industry.ppu >= 1.2f && Industry.chance(0.09f * s.heat, amount)){
            Grit.mote(b.x + Mathf.range(half * 0.8f), b.y + Mathf.range(half * 0.8f), Mathf.random(0.1f, 0.22f),
                Mathf.random(50f, 90f), Mathf.random(0.4f, 0.75f), tmp.r, tmp.g, tmp.b);
        }
    }

    static void neoplasm(Building b, Industry.State s, float amount, float a, float half){
        float beat = 0.6f + 0.4f * Mathf.pow(Math.abs(Mathf.sin(Industry.time / 26f + b.id)), 3f);
        Draw.blend(Blending.additive);
        Draw.z(zOver);
        Draw.color(1f, 0.24f, 0.22f, 0.11f * a * beat);
        Draw.rect(Puffs.soft(), b.x, b.y, half * 2.8f, half * 2.8f);
        if(Industry.ppu > 1.5f) Haze.add(b.x, b.y + half * 0.5f, half, a * 0.7f, b.id % 100);
        if(Industry.ppu >= 1.2f && Industry.chance(0.07f * s.heat, amount)){
            Grit.mote(b.x + Mathf.range(half * 0.8f), b.y + Mathf.range(half * 0.8f), Mathf.random(0.05f, 0.14f),
                Mathf.random(70f, 130f), Mathf.random(0.5f, 0.9f), 0.95f, 0.3f, 0.3f);
        }
    }
}
