package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.util.Time;
import mindustry.entities.pattern.ShootAlternate;
import mindustry.graphics.Layer;
import mindustry.world.blocks.defense.turrets.ContinuousTurret;
import mindustry.world.blocks.defense.turrets.LaserTurret;
import mindustry.world.blocks.defense.turrets.LiquidTurret;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.draw.DrawTurret;

/**
 * Нагрев стволов: после долгой стрельбы передняя часть башни раскаляется докрасна, из дула тянется дымок,
 * у турелей с охлаждением вместо этого валит пар. Нагрев — своя картинка, на перезарядку и урон не влияет.
 * Жидкостные турели (брызги воды/шлака/арксита) не греются: стрелять «раскалённой водой» нечем.
 */
final class TurretFx{
    /** За сколько тиков непрерывного луча ствол нагревается полностью и за сколько остывает. */
    static final float beamHeat = 240f, coolTime = 480f;
    /** Высоты (доли спрайта снизу вверх) и непрозрачность накала в них: вверху спрайта — дула. */
    static final float[] heights = {0.34f, 0.55f, 0.75f, 1f};
    static final float[] alphas = {0f, 0.28f, 0.62f, 0.95f};
    /** Цвет накала по тем же высотам: тёмно-красный у основания → оранжевый у дула. */
    static final float[][] colors = {{0.75f, 0.03f, 0f}, {0.95f, 0.09f, 0f}, {1f, 0.24f, 0.02f}, {1f, 0.5f, 0.1f}};
    static final float[] verts = new float[24];
    static final Color tmp = new Color();

    private TurretFx(){}

    static void visit(Turret.TurretBuild b, Industry.State s, float amount){
        Turret block = (Turret)b.block;
        if(block instanceof LiquidTurret || block instanceof mindustry.world.blocks.defense.turrets.ContinuousLiquidTurret) return;

        float now = Time.time, dt = Industry.dt;
        boolean fresh = Industry.fresh(s);
        if(fresh){
            //вернулась в кадр: остыла на прошедшее время
            s.temp = s.shots < 0 ? 0f : Math.max(0f, s.temp - (now - s.lastSeen) / coolTime);
            s.shots = b.totalShots;
        }
        s.lastSeen = now;
        int fired = b.totalShots - s.shots;
        s.shots = b.totalShots;

        boolean cooled = block.coolant != null && b.liquids != null && b.liquids.currentAmount() > 0.05f && block.coolant.efficiency(b) > 0f;
        boolean beam = (b instanceof LaserTurret.LaserTurretBuild l && l.bullets.any())
            || (b instanceof ContinuousTurret.ContinuousTurretBuild c && c.bullets.any());

        if(beam){
            s.temp += dt / beamHeat * (cooled ? 0.7f : 1f);
            s.lastShot = now;
        }else if(fired > 0){
            //за выстрел — тем больше, чем реже турель стреляет; залпы делим на число пуль
            float gain = Mathf.clamp(block.reload / 420f / Math.max(1, block.shoot.shots), 0.008f, 0.3f);
            s.temp += gain * Math.min(fired, 8) * (cooled ? 0.7f : 1f);
            s.lastShot = now;
        }else if(now - s.lastShot > Math.min(block.reload * 1.15f, 220f) + 20f){
            s.temp -= dt / coolTime * (cooled ? 1.6f : 1f);
        }
        s.temp = Mathf.clamp(s.temp);
        if(s.temp < 0.12f) return;
        //как у заводов: когда дымящих много, каждый дымит реже и частицы не вытесняют чужие
        if(s.temp > 0.3f) Industry.active++;

        boolean firing = now - s.lastShot < 30f;
        float glow = Mathf.clamp((s.temp - 0.2f) / 0.75f) * (cooled ? 0.55f : 1f) * Math.min(amount, 1.6f);
        if(glow > 0.01f) glow(b, block, glow);
        if(dt > 0f) fumes(b, block, s, cooled, firing, amount);
    }

    static void glow(Turret.TurretBuild b, Turret block, float glow){
        TextureRegion r = block.drawer instanceof DrawTurret d && d.preview != null && d.preview.found() ? d.preview : block.region;
        if(r == null || !r.found()) return;
        float x = b.x + b.recoilOffset.x, y = b.y + b.recoilOffset.y, rot = b.drawrot();
        float flicker = 1f - 0.07f * Mathf.absin(Time.time + b.id * 7f, 5f, 1f);

        Draw.z(Layer.turretHeat + 0.05f);
        //обычным смешиванием — металл краснеет, добавочным — светится
        gradient(r, x, y, rot, Math.min(1f, glow * 0.85f * flicker), 1f);
        Draw.blend(Blending.additive);
        gradient(r, x, y, rot, Math.min(1f, glow * glow * 0.6f * flicker), 0.85f);
        Draw.blend();
    }

    /** Спрайт, нарисованный полосами с разной прозрачностью и цветом по высоте: накал только там, где есть пиксели. */
    static void gradient(TextureRegion r, float x, float y, float rot, float alpha, float bright){
        float w = r.width * r.scl() * Draw.xscl, h = r.height * r.scl() * Draw.yscl;
        float cos = Mathf.cosDeg(rot), sin = Mathf.sinDeg(rot);
        float clear = Color.clearFloatBits;
        for(int i = 0; i + 1 < heights.length; i++){
            float f0 = heights[i], f1 = heights[i + 1];
            float c0 = Color.toFloatBits(colors[i][0] * bright, colors[i][1] * bright, colors[i][2] * bright, alphas[i] * alpha);
            float c1 = Color.toFloatBits(colors[i + 1][0] * bright, colors[i + 1][1] * bright, colors[i + 1][2] * bright, alphas[i + 1] * alpha);
            float y0 = (f0 - 0.5f) * h, y1 = (f1 - 0.5f) * h;
            float v0 = Mathf.lerp(r.v2, r.v, f0), v1 = Mathf.lerp(r.v2, r.v, f1);
            //порядок углов — как у спрайтового батча: низ-лево, верх-лево, верх-право, низ-право
            vert(0, x, y, -w / 2f, y0, cos, sin, c0, r.u, v0, clear);
            vert(6, x, y, -w / 2f, y1, cos, sin, c1, r.u, v1, clear);
            vert(12, x, y, w / 2f, y1, cos, sin, c1, r.u2, v1, clear);
            vert(18, x, y, w / 2f, y0, cos, sin, c0, r.u2, v0, clear);
            Draw.vert(r.texture, verts, 0, 24);
        }
    }

    static void vert(int i, float x, float y, float lx, float ly, float cos, float sin, float color, float u, float v, float mix){
        verts[i] = x + lx * cos - ly * sin;
        verts[i + 1] = y + lx * sin + ly * cos;
        verts[i + 2] = color;
        verts[i + 3] = u;
        verts[i + 4] = v;
        verts[i + 5] = mix;
    }

    /** Дым из дула (после долгой стрельбы) или пар от охлаждения. */
    static void fumes(Turret.TurretBuild b, Turret block, Industry.State s, boolean cooled, boolean firing, float amount){
        if(cooled){
            if(s.temp < 0.25f) return;
            float rate = (firing ? 0.22f : 0.12f) * (s.temp - 0.15f) * (0.6f + 0.35f * block.size);
            if(!Industry.chance(rate, amount)) return;
            //пар — по всей башне, белый с оттенком охладителя
            float half = block.size * 2.6f;
            float x = b.x + Mathf.range(half), y = b.y + Mathf.range(half);
            tmp.set(b.liquids.current().color).lerp(Color.white, 0.75f);
            Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, x, y, Mathf.random(32f, 60f), Puffs.zSmokeGround);
            p.vx = Mathf.range(0.1f);
            p.vy = Mathf.random(0.14f, 0.36f);
            p.drag = 0.015f;
            p.r0 = Mathf.random(1.2f, 2.2f);
            p.r1 = Mathf.random(4f, 6.5f) * (0.75f + 0.2f * block.size);
            Puffs.color(p, tmp.r, tmp.g, tmp.b, 0.5f);
            return;
        }
        if(s.temp < 0.45f) return;
        float rate = (firing ? 0.16f : 0.3f) * (s.temp - 0.35f) * (0.7f + 0.25f * block.size);
        if(!Industry.chance(rate, amount)) return;

        float side = block.shoot instanceof ShootAlternate alt && alt.barrels > 1
            ? (Mathf.random(alt.barrels - 1) - (alt.barrels - 1) / 2f) * alt.spread
            : Mathf.range(block.xRand * 0.5f);
        float ang = b.rotation - 90f;
        float x = b.x + b.recoilOffset.x + Mathf.cosDeg(ang) * (block.shootX + side) - Mathf.sinDeg(ang) * block.shootY;
        float y = b.y + b.recoilOffset.y + Mathf.sinDeg(ang) * (block.shootX + side) + Mathf.cosDeg(ang) * block.shootY;

        Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, x, y, Mathf.random(48f, 85f), Puffs.zSmokeGround);
        float push = firing ? 0.18f : 0.02f;
        p.vx = Mathf.cosDeg(b.rotation) * push + Mathf.range(0.07f);
        p.vy = Mathf.sinDeg(b.rotation) * push + Mathf.random(0.1f, 0.24f);
        p.drag = 0.012f;
        p.r0 = Mathf.random(0.8f, 1.5f);
        p.r1 = Mathf.random(3.6f, 6f) * (0.75f + 0.2f * block.size);
        float gray = Mathf.random(0.34f, 0.5f);
        Puffs.color(p, gray, gray * 0.97f, gray * 0.95f, 0.65f);
    }
}
