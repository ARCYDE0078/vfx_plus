package shadersmod;

import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.type.Item;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.meta.BlockGroup;

/**
 * Ядро: вспышка цвета ресурса, когда что-то приходит; дым из пробоин и тревожные мигалки, когда ядро повреждено.
 *
 * Запас у ядер команды общий, поэтому приход видно только по росту запаса; из нескольких ядер мигают те,
 * к которым что-то подведено.
 */
final class CoreFx{
    static final Color alarm = Color.valueOf("ff3b30"), alarmCore = Color.valueOf("ffd0c8"), fire = Color.valueOf("ff8a30");
    static final Color tmp = new Color();

    private CoreFx(){}

    static void visit(CoreBlock.CoreBuild b, Industry.State s, float amount){
        boolean fresh = Industry.fresh(s);
        Seq<Item> items = Vars.content.items();
        if(s.counts == null || s.counts.length != items.size){
            s.counts = new int[items.size];
            fresh = true;
        }
        Item most = null;
        int best = 0;
        for(int i = 0; i < items.size; i++){
            int now = b.items.get(items.get(i)), got = now - s.counts[i];
            s.counts[i] = now;
            if(!fresh && got > best){
                best = got;
                most = items.get(i);
            }
        }

        if(fresh){
            s.flash = 0f;
            s.cool = 0f;
        }
        s.flash = Math.max(0f, s.flash - Industry.dt / 26f);
        s.cool -= Industry.dt;
        //не чаще раза в 0.8 с: при сплошном потоке это спокойный пульс, а не мигание
        if(most != null && s.cool <= 0f && receives(b)){
            s.flash = 1f;
            s.cool = 48f;
            s.item = most;
        }
        if(s.flash > 0f && s.item != null) pulse(b, s, amount);
        damage(b, amount);
    }

    static boolean receives(CoreBlock.CoreBuild b){
        if(fed(b)) return true;
        Team team = b.team;
        for(CoreBlock.CoreBuild other : team.cores()){
            if(fed(other)) return false;
        }
        //ни к одному ничего не подведено: носят юниты или разгрузочная площадка
        return true;
    }

    static boolean fed(Building core){
        for(Building o : core.proximity){
            if(o.block.group == BlockGroup.transportation && (!o.block.rotate || o.front() == core)) return true;
        }
        return false;
    }

    static void pulse(CoreBlock.CoreBuild b, Industry.State s, float amount){
        float k = s.flash, a = Math.min(1f, amount);
        float half = b.block.size * 4f;
        Color c = tmp.set(s.item.color);
        float v = Math.max(c.r, Math.max(c.g, c.b));
        //уголь и графит почти чёрные: добавочным их не видно
        c.lerp(Color.white, v < 0.65f ? 0.55f : 0.25f);

        Draw.z(Layer.effect + 0.01f);
        Draw.blend(Blending.additive);
        Draw.color(c.r, c.g, c.b, 0.3f * k * a);
        Draw.rect(Puffs.soft(), b.x, b.y, half * 1.9f, half * 1.9f);
        Draw.color(c.r, c.g, c.b, 0.55f * k * a);
        Lines.stroke(0.3f + 1f * k);
        Lines.square(b.x, b.y, half * (0.35f + 0.75f * (1f - k * k)));
        //крупинки стекаются от краёв к середине
        for(int i = 0; i < 8; i++){
            float ang = i * 45f + Mathf.randomSeedRange(b.id * 19L + i, 20f);
            float d = 2f + (half + 5f) * k * Mathf.randomSeed(b.id * 23L + i, 0.75f, 1.15f);
            Draw.color(c.r, c.g, c.b, Math.min(1f, k * 2.2f) * 0.8f * a);
            Fill.square(b.x + Mathf.cosDeg(ang) * d, b.y + Mathf.sinDeg(ang) * d, 0.35f + 0.65f * k, 45f);
        }
        Draw.blend();
        Industry.light(b.x, b.y, half * 2.5f, 0.3f * k * a, s.item.color);
    }

    static void damage(CoreBlock.CoreBuild b, float amount){
        float hf = b.healthf();
        if(hf <= 0f) return;
        boolean attacked = hf < 0.97f && b.wasRecentlyDamaged();
        if(hf >= 0.8f && !attacked) return;

        float a = Math.min(1f, amount);
        int size = b.block.size;
        float half = size * 4f;

        if(hf < 0.8f){
            float sev = (0.8f - hf) / 0.8f;
            Industry.active++;
            int holes = 1 + Math.min(3, (int)((0.8f - hf) / 0.18f));
            for(int i = 0; i < holes; i++){
                //пробоины всегда на одних и тех же местах
                float x = b.x + Mathf.randomSeedRange(b.id * 131L + i, half * 0.65f);
                float y = b.y + Mathf.randomSeedRange(b.id * 137L + i, half * 0.65f);
                if(hf < 0.55f){
                    float flick = 0.7f + 0.3f * Mathf.absin(Time.time + i * 41f, 2.2f, 1f);
                    Draw.z(Layer.effect + 0.02f);
                    Draw.blend(Blending.additive);
                    Draw.color(fire.r, fire.g, fire.b, 0.5f * flick * a);
                    Draw.rect(Puffs.soft(), x, y, 9f, 9f);
                    Draw.color(1f, 0.85f, 0.5f, flick * a);
                    Fill.circle(x, y, 1.3f * flick);
                    Draw.blend();
                    Industry.light(x, y, 24f, 0.22f * flick * a, fire);
                    if(Industry.chance(0.025f, amount)){
                        Puffs.spark(x, y, Mathf.random(20f, 160f), Mathf.random(0.8f, 2f), Mathf.random(12f, 24f));
                    }
                }
                if(Industry.chance(0.13f + 0.18f * sev, amount)){
                    Puffs.Puff p = Puffs.obtain(Puffs.SMOKE, x + Mathf.range(2f), y + Mathf.range(2f), Mathf.random(90f, 160f), Puffs.zSmokeGround);
                    p.vx = Mathf.range(0.08f) + 0.08f;
                    p.vy = Mathf.random(0.22f, 0.45f);
                    p.drag = 0.01f;
                    p.r0 = Mathf.random(2f, 3.2f);
                    p.r1 = Mathf.random(7f, 11f) * (0.7f + 0.12f * size);
                    //на тёмном полу чёрный дым теряется: он серый, чем хуже ядру — тем темнее
                    float g = Mathf.random(0.34f, 0.48f) - 0.2f * sev;
                    Puffs.color(p, g, g * 0.96f, g * 0.94f, 0.7f + 0.2f * sev);
                }
            }
        }

        if(hf < 0.5f || attacked) beacons(b, a);
    }

    /** Красные мигалки по углам: горят по очереди и крутят два луча. */
    static void beacons(CoreBlock.CoreBuild b, float a){
        float half = b.block.size * 4f - 2.5f;
        Draw.z(Layer.effect + 0.04f);
        Draw.blend(Blending.additive);
        for(int i = 0; i < 4; i++){
            float x = b.x + (i == 0 || i == 3 ? -half : half), y = b.y + (i < 2 ? -half : half);
            float blink = Mathf.pow(Mathf.absin(Time.time + (i % 2) * 22f, 7f, 1f), 2f);
            float spin = Time.time * 5f + i * 90f;
            float near = Color.toFloatBits(alarm.r, alarm.g, alarm.b, 0.34f * a);
            float far = Color.toFloatBits(alarm.r, alarm.g, alarm.b, 0f);
            Draw.color();
            for(int k = 0; k < 2; k++){
                float an = spin + k * 180f;
                float x1 = x + Mathf.cosDeg(an - 16f) * 22f, y1 = y + Mathf.sinDeg(an - 16f) * 22f;
                float x2 = x + Mathf.cosDeg(an + 16f) * 22f, y2 = y + Mathf.sinDeg(an + 16f) * 22f;
                Fill.quad(x, y, near, x, y, near, x1, y1, far, x2, y2, far);
            }
            Draw.color(alarm.r, alarm.g, alarm.b, (0.12f + 0.45f * blink) * a);
            Draw.rect(Puffs.soft(), x, y, 9f, 9f);
            Draw.color(alarmCore.r, alarmCore.g, alarmCore.b, (0.5f + 0.5f * blink) * a);
            Fill.circle(x, y, 1.3f);
        }
        Draw.blend();
        float blink = Mathf.absin(Time.time, 7f, 1f);
        Industry.light(b.x, b.y, half * 3f + 24f, (0.06f + 0.2f * blink) * a, alarm);
    }
}
