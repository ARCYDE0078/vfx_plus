package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.util.Time;
import mindustry.Vars;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.world.blocks.units.RepairTower;
import mindustry.world.blocks.units.RepairTurret;

/**
 * Ремонт: по постройке, которую лечат (проектором, регенератором, пулей ремонтного дрона), пляшет сварка;
 * у ремонтных турелей и башен она на юните, которого они чинят. Только картинка.
 */
final class RepairFx{
    /** Сколько тиков после лечения ещё варим: проекторы лечат толчками раз в несколько секунд. */
    static final float after = 60f;
    static final float zBlock = Layer.effect + 0.02f, zUnit = Layer.flyingUnit + 1.2f;
    static final Color glow = Color.valueOf("7dffc0"), core = Color.valueOf("f2fff9");

    private RepairFx(){}

    static void block(Building b, float amount){
        float k = b.wasRecentlyHealed(35f) ? 1f : 0.55f;
        Industry.active++;
        int spots = b.block.size >= 3 ? 2 : 1;
        float half = b.block.size * 4f - 2f;
        for(int i = 0; i < spots; i++){
            //сварка перескакивает по блоку: на месте держится несколько тиков, моменты у всех разные
            float t = (Time.time + Mathf.randomSeed(b.id * 31L + i, 0f, 100f)) / 14f;
            long step = (long)t;
            long seed = b.id * 1009L + step * 31L + i;
            float p = t - step;
            //мелочь варят с перерывами: иначе ряд стен под проектором горит гирляндой
            if(b.block.size < 3 && Mathf.randomSeed(seed + 11, 0f, 1f) > (b.block.size == 1 ? 0.4f : 0.75f)) continue;
            float x = b.x + Mathf.randomSeedRange(seed, half), y = b.y + Mathf.randomSeedRange(seed + 7919, half);
            //и ведёт короткий шов
            float dir = Mathf.randomSeed(seed + 3, 0f, 360f);
            float tx = x + Mathf.cosDeg(dir) * p * 3f, ty = y + Mathf.sinDeg(dir) * p * 3f;
            torch(x, y, tx, ty, zBlock, k, amount, b.id + i);
        }
    }

    static void point(RepairTurret.RepairPointBuild b, float amount){
        Unit u = b.target;
        //конец луча считает ванильная отрисовка; пока луча не было — там нули
        if(u == null || !u.isValid() || b.strength < 0.15f || !b.lastEnd.within(u, u.hitSize + 4f)) return;
        if(u.inFogTo(Vars.player.team()) || !Industry.view.contains(b.lastEnd.x, b.lastEnd.y)) return;
        Industry.active++;
        torch(b.lastEnd.x, b.lastEnd.y, b.lastEnd.x, b.lastEnd.y, zUnit, b.strength, amount, b.id);
    }

    static void tower(RepairTower.RepairTowerBuild b, float amount){
        float k = b.warmup;
        if(k < 0.15f) return;
        int n = Math.min(b.targets.size, 12);
        for(int i = 0; i < n; i++){
            Unit u = b.targets.get(i);
            if(!u.isValid() || !u.damaged() || u.inFogTo(Vars.player.team()) || !Industry.view.contains(u.x, u.y)) continue;
            Industry.active++;
            long seed = u.id * 1013L + (long)((Time.time + u.id % 13) / 9f);
            float r = u.hitSize * 0.3f;
            float x = u.x + Mathf.randomSeedRange(seed, r), y = u.y + Mathf.randomSeedRange(seed + 5, r);
            torch(x, y, x, y, zUnit, k, amount, u.id);
        }
    }

    /** Горящая точка сварки в (x, y), остывающий шов от (fx, fy), искры и свет. */
    static void torch(float fx, float fy, float x, float y, float z, float k, float amount, int seed){
        float flick = 0.7f + 0.3f * Mathf.absin(Time.time + seed % 17 * 3f, 1.3f, 1f);
        float a = Math.min(1f, amount) * k;

        Draw.z(z);
        Draw.blend(Blending.additive);
        if(fx != x || fy != y){
            Draw.color(1f, 0.62f, 0.28f, 0.8f * a);
            Lines.stroke(0.8f);
            Lines.line(fx, fy, x, y);
        }
        //свечение чуть ниже: у него своя текстура, и так все ореолы рисуются одной пачкой, а не по одному
        Draw.z(z - 0.004f);
        Draw.color(glow.r, glow.g, glow.b, 0.6f * a * flick);
        Draw.rect(Puffs.soft(), x, y, 10f, 10f);
        Draw.z(z);
        Draw.color(core.r, core.g, core.b, a * flick);
        Fill.circle(x, y, 1f * flick);
        Lines.stroke(0.45f);
        Lines.lineAngleCenter(x, y, 0f, 6f * flick);
        Lines.lineAngleCenter(x, y, 90f, 6f * flick);
        Draw.blend();

        Industry.light(x, y, 20f, 0.35f * a * flick, glow);
        if(Industry.ppu >= 0.9f && Industry.chance(0.18f, amount)){
            Puffs.Puff p = Puffs.spark(x, y, Mathf.random(360f), Mathf.random(0.7f, 2f), Mathf.random(9f, 18f));
            p.layer = z + 0.01f;
        }
    }
}
