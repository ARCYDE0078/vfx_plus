package shadersmod;

import arc.graphics.Color;
import arc.math.Mathf;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Liquids;
import mindustry.world.blocks.production.Fracker;
import mindustry.world.blocks.production.SolidPump;

/**
 * Насосы, что тянут из самой земли. Нефтяная вышка: вокруг расползаются чёрные лужи, из-под ротора брызжет нефть,
 * иногда она плюётся сильнее, а на подачу песка пылит. Гидронасос: земля намокает, по лужицам идут круги,
 * с ротора срываются капли и висит водяная пыль. Только картинка; ползунок — тот же, что у буров.
 */
final class PumpFx{
    /** Нефть — чёрная, плотная, с холодным бликом; вода — прозрачная голубая с белой каймой. */
    static final Color oilBody = new Color(0.05f, 0.045f, 0.06f, 1f), oilShine = new Color(0.55f, 0.6f, 0.78f, 1f);
    static final Color waterBody = new Color(0.28f, 0.52f, 0.9f, 1f), waterShine = new Color(0.82f, 0.94f, 1f, 1f);
    static final Color sand = new Color(0.86f, 0.74f, 0.53f, 1f);
    static final Color dampSoil = new Color(0.14f, 0.11f, 0.14f, 1f);

    /** Ванильный шанс «дробления» у вышки, пока мы его обнулили; 0 — не трогали. */
    private static float puffChance;

    private PumpFx(){}

    /**
     * Ванильные серые квадраты над вышкой спорят с эффектами мода: пока ползунок буров не на нуле, их нет.
     * Обнуляется только шанс (сам эффект на месте — по нему Lights отличает производство от попаданий);
     * в меню значение возвращается, чтобы патч карты видел настоящее.
     */
    static void vanillaPuffs(){
        if(!(Blocks.oilExtractor instanceof SolidPump oil)) return;
        if(!Vars.state.isMenu() && Puffs.amount(FxSettings.drills) > 0f){
            if(oil.updateEffectChance > 0f){
                puffChance = oil.updateEffectChance;
                oil.updateEffectChance = 0f;
            }
        }else if(puffChance > 0f){
            if(oil.updateEffectChance == 0f) oil.updateEffectChance = puffChance;
            puffChance = 0f;
        }
    }

    static void visit(SolidPump.SolidPumpBuild b, Industry.State s){
        boolean fresh = Industry.fresh(s);
        float dt = Industry.dt, amount = Industry.drills;
        float warm = b.efficiency > 0f ? Mathf.clamp(b.warmup) : 0f;
        boolean working = warm > 0.1f;
        boolean fracks = b instanceof Fracker.FrackerBuild;
        float used = fracks ? ((Fracker.FrackerBuild)b).accumulator : 0f;
        if(fresh){
            s.heat = warm;
            s.spoil = working ? 1f : 0f;
            s.progress = used;
        }
        boolean fed = false;
        if(dt > 0f){
            s.heat = Mathf.approach(s.heat, warm, 0.02f * dt);
            //натекает за ~15 секунд, высыхает за минуту
            s.spoil = Mathf.approach(s.spoil, working ? 1f : 0f, dt / (working ? 900f : 3600f));
            //накопитель сбросился — вышка взяла новую порцию песка
            fed = !fresh && used < s.progress - 1f;
            s.progress = used;
        }

        SolidPump pump = (SolidPump)b.block;
        boolean oil = pump.result == Liquids.oil;
        int size = b.block.size;
        float wet = s.spoil * Math.min(amount, 1f);
        if(oil) Stains.puddle(b.x, b.y, size, b.id, oilBody, wet * 0.9f, oilShine, wet * 0.6f);
        else{
            Stains.damp(b.x, b.y, size, b.id, dampSoil, wet * 0.6f);
            Stains.puddle(b.x, b.y, size, b.id, waterBody, wet * 0.56f, waterShine, wet * 0.6f);
        }
        if(s.heat < 0.05f || Industry.ppu < 1.2f) return;
        Industry.active++;

        float half = size * Vars.tilesize / 2f;
        //ротор: капли срываются по касательной в ту же сторону, куда он крутится
        float spin = b.pumpTime * pump.rotateSpeed;
        if(oil) oil(b, s, amount, half, spin, fed);
        else water(b, s, amount, half, spin, pump.result.color);
    }

    static void oil(SolidPump.SolidPumpBuild b, Industry.State s, float amount, float half, float spin, boolean fed){
        if(Industry.chance(0.14f * s.heat, amount)){
            float th = spin + Mathf.random(360f);
            float shade = Mathf.random(0.6f, 1.4f);
            Grit.spray(b.x + Mathf.cosDeg(th) * half * 0.55f, b.y + Mathf.sinDeg(th) * half * 0.55f, th + 65f,
                Mathf.random(0.3f, 0.65f), Mathf.random(0.5f, 1.1f), Mathf.random(0.6f, 0.95f),
                0.09f * shade, 0.08f * shade, 0.09f * shade);
        }
        if(Industry.chance(0.04f * s.heat * s.spoil, amount)) onPool(b, 0.25f, Mathf.random(0.7f, 1.3f), 0.45f, Mathf.random(26f, 40f), oilShine, 0.55f);
        if(Industry.dt > 0f){
            s.emit -= Industry.dt;
            if(s.emit <= 0f){
                //плевок раз в три-пять секунд
                s.emit = Mathf.random(170f, 300f);
                int drops = Industry.count(9f, amount);
                for(int i = 0; i < drops; i++){
                    Grit.spray(b.x + Mathf.range(2f), b.y + Mathf.range(2f), Mathf.random(360f),
                        Mathf.random(0.2f, 0.75f), Mathf.random(1.2f, 2.1f), Mathf.random(0.7f, 1.2f), 0.08f, 0.07f, 0.08f);
                }
                Grit.ripple(b.x, b.y, half * 0.25f, half * 0.95f, 1.6f, 24f, Grit.zDust, 0.08f, 0.07f, 0.08f, 0.35f);
            }
        }
        if(fed){
            int puffs = Industry.count(5f, amount);
            for(int i = 0; i < puffs; i++){
                Grit.dust(b.x + Mathf.range(half * 0.5f), b.y + Mathf.range(half * 0.5f), Mathf.random(360f),
                    Mathf.random(0.2f, 0.45f), 1f, Mathf.random(3.2f, 4.6f), Mathf.random(35f, 55f), sand.r, sand.g, sand.b, 0.5f);
            }
        }
    }

    static void water(SolidPump.SolidPumpBuild b, Industry.State s, float amount, float half, float spin, Color c){
        float r = Mathf.lerp(c.r, 1f, 0.55f), g = Mathf.lerp(c.g, 1f, 0.55f), bl = Mathf.lerp(c.b, 1f, 0.55f);
        if(Industry.chance(0.2f * s.heat, amount)){
            float th = spin + Mathf.random(360f);
            Grit.spray(b.x + Mathf.cosDeg(th) * half * 0.6f, b.y + Mathf.sinDeg(th) * half * 0.6f, th + 70f,
                Mathf.random(0.35f, 0.7f), Mathf.random(0.4f, 1f), Mathf.random(0.45f, 0.75f), r, g, bl);
        }
        if(Industry.chance(0.06f * s.heat * s.spoil, amount)) onPool(b, 0.3f, Mathf.random(1.3f, 2.3f), 0.5f, Mathf.random(34f, 52f), waterShine, 0.55f);
        if(Industry.chance(0.035f * s.heat, amount)){
            Grit.dust(b.x + Mathf.range(half * 0.7f), b.y + Mathf.range(half * 0.7f), Mathf.random(360f),
                Mathf.random(0.1f, 0.35f), 2f, Mathf.random(6f, 8.5f), Mathf.random(60f, 90f), r, g, bl, 0.3f).drag = 0.025f;
        }
    }

    /** Круг на одной из луж: у воды — рябь, у нефти — лопнувший пузырь. */
    static void onPool(SolidPump.SolidPumpBuild b, float r0, float r1, float stroke, float life, Color c, float alpha){
        float[] pools = Stains.pools(b.block.size, b.id);
        if(pools == null) return;
        int i = Mathf.random(pools.length / 3 - 1) * 3;
        float spread = pools[i + 2] * 0.5f;
        Grit.ripple(b.x + pools[i] + Mathf.range(spread), b.y + pools[i + 1] + Mathf.range(spread), r0, r1, stroke, life,
            Stains.zStain + 0.1f, c.r, c.g, c.b, alpha);
    }
}
