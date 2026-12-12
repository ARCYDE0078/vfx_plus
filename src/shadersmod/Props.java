package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.BlockDestroyEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Building;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.environment.Floor;

/**
 * Мелкие физические предметы с тенью и условной высотой z — та же физика, что у осколков (Shards),
 * но предмет — целый спрайт (Draw.rect), а не кусок иконки:
 *  - ресурсы из разрушенной постройки (ровно те, что в ней лежали; при взрыве часть разлетается раскалённой);
 *  - камешки/крошка при постройке блока (спавнит Puffs.onBuild).
 * Упавшее в жидкость не прыгает, а быстро тонет со всплеском.
 */
final class Props{
    static final int cap = 2000;
    static final Prop[] ring = new Prop[cap];
    static int head, alive;

    static final int ITEM = 0, PEBBLE = 1;

    static final float gravity = 0.11f;
    /** В воздухе: выше построек и наземных юнитов, ниже авиации (как осколки). */
    static final float zAir = Layer.flyingUnitLow - 0.4f;
    /** На земле: над лежащими осколками (debris+1), под постройками. */
    static final float zGround = Layer.debris + 1.4f;
    /** Раскалённая копия в воздухе: внутри захвата свечения PostFx → bloom + отражение в жидкости. */
    static final float zHeat = Layer.bullet + 0.52f;
    /** Тонет за столько тиков (раньше осколки тонули 45 — просили быстрее). */
    static final float sinkTicks = 16f;

    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color tmp = new Color();
    static TextureRegion white;

    static final class Prop{
        boolean active, landed, sinking;
        int kind;
        TextureRegion region;
        /** Ресурс (у ITEM): торий и кинетический сплав светятся и на земле (Glow). */
        Item item;
        float w, h;
        float x, y, z, vx, vy, vz, rot, vrot;
        float life, lifetime, heat, heatDecay, sink, bounce, friction;
        /** Цвет тела и цвет свечения. */
        float r, g, b, hr, hg, hb;
    }

    private Props(){}

    static void init(){
        for(int i = 0; i < cap; i++) ring[i] = new Prop();
        white = Core.atlas.white();

        Events.on(BlockDestroyEvent.class, e -> {
            try{
                onBlock(e.tile);
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] item spill", t);
            }
        });
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, Props::draw);
    }

    static void clear(){
        for(Prop p : ring) p.active = false;
        alive = 0;
    }

    static float amount(String key){
        if(!FxSettings.on()) return 0f;
        return FxSettings.get(key) / 100f;
    }

    static float lifeTicks(){
        return FxSettings.get(FxSettings.shardLife) * 60f;
    }

    static Prop obtain(int kind, TextureRegion region, float w, float h, float x, float y, float z){
        Prop p = ring[head];
        head = (head + 1) % cap;
        if(!p.active) alive++;
        p.active = true;
        p.kind = kind;
        p.region = region;
        p.item = null;
        p.w = w;
        p.h = h;
        p.x = x;
        p.y = y;
        p.z = z;
        p.vx = p.vy = p.vz = 0f;
        p.rot = rand.random(360f);
        p.vrot = 0f;
        p.life = 0f;
        p.lifetime = 300f;
        p.heat = 0f;
        p.heatDecay = 1f / 60f;
        p.sink = 0f;
        p.bounce = 0.3f;
        p.friction = 0.22f;
        p.landed = false;
        p.sinking = false;
        p.r = p.g = p.b = 1f;
        p.hr = 1f;
        p.hg = 0.45f;
        p.hb = 0.12f;
        return p;
    }

    // ---------- ресурсы из разрушенной постройки ----------

    static void onBlock(Tile tile){
        float a = amount(FxSettings.items);
        if(a <= 0f || tile == null || Vars.state.isMenu()) return;
        Building build = tile.build;
        //событие приходит ДО onDestroyed/tile.remove — предметы ещё в постройке
        if(build == null || build.items == null) return;
        int total = build.items.total();
        if(total <= 0) return;
        if(build.inFogTo(Vars.player.team())) return;
        if(!Shards.visible(build.x, build.y, 80f)) return;

        Block block = build.block;
        int size = block.size;

        //взрыв считаем как ваниль (BuildingComp.onDestroyed): сила от взрывчатости/горючести/заряда содержимого
        int itemCap = build.explosionItemCap();
        float explosiveness = block.baseExplosiveness, flammability = 0f, power = 0f;
        for(Item item : Vars.content.items()){
            int am = Math.min(build.items.get(item), itemCap);
            if(am <= 0) continue;
            explosiveness += item.explosiveness * am;
            flammability += item.flammability * am;
            power += item.charge * Mathf.pow(am, 1.1f) * 150f;
        }
        if(block.hasLiquids && build.liquids != null){
            for(Liquid l : Vars.content.liquids()){
                float am = build.liquids.get(l);
                if(am <= 0f) continue;
                flammability += l.flammability * am / 2f;
                explosiveness += l.explosiveness * am / 2f;
            }
        }
        if(block.consPower != null && block.consPower.buffered && build.power != null){
            power += build.power.status * block.consPower.capacity;
        }
        float blast = explosiveness * 3.5f * block.explosivenessScale + flammability * block.flammabilityScale * 0.6f + power / 250f;
        //пороги — как у ванильных звуков/ударной волны: заметный взрыв, а не любой хлопок
        boolean boom = explosiveness * 3.5f * block.explosivenessScale > 15f || flammability * block.flammabilityScale > 5f || power > 2000f;
        float strength = boom ? Mathf.clamp(blast / 140f, 0.25f, 1f) : 0f;

        //сколько штук высыпать: малые количества — один к одному (3 меди на конвейере = 3 меди на земле),
        //большие (хранилища, ядро) — ограничено размером блока, пропорционально содержимому
        int pieces = Math.min(total, Mathf.clamp(Math.round((3f + size * size * 2.5f) * a), 1, 60));
        float half = size * Vars.tilesize / 2f;
        float life = lifeTicks();
        int spawned = 0, limit = Math.round(pieces * 1.3f) + 4;

        for(Item item : Vars.content.items()){
            int am = build.items.get(item);
            if(am <= 0) continue;
            int n = Math.max(1, Math.round(pieces * (am / (float)total)));
            n = Math.min(n, am);
            TextureRegion icon = item.fullIcon;
            if(icon == null || !icon.found()) continue;
            for(int k = 0; k < n && spawned < limit; k++, spawned++){
                float ox = rand.range(half * 0.75f), oy = rand.range(half * 0.75f);
                Prop p = obtain(ITEM, icon, 5.5f, 5.5f, build.x + ox, build.y + oy, 2f + size);
                p.item = item;
                float ang = (Math.abs(ox) + Math.abs(oy) < 0.5f ? rand.random(360f) : Mathf.angle(ox, oy)) + rand.range(40f);
                boolean flyer = boom && rand.chance(0.3f + 0.45f * strength);
                float spd;
                if(flyer){
                    //отлетает: далеко, высоко, раскалённым — светится и тлеет на лету
                    //высота полёта до ~40 ед.: выше — ресурс раздувается (масштаб от высоты) в пятно на пол-экрана
                    spd = rand.random(1.6f, 3.4f) * (0.7f + strength * 0.8f);
                    p.vz = rand.random(1.5f, 2.8f) * (0.85f + strength * 0.3f);
                    p.vrot = rand.range(22f);
                    p.heat = rand.random(0.6f, 1f) * Math.max(0.5f, strength);
                    p.heatDecay = 1f / rand.random(70f, 140f);
                }else{
                    //просто высыпается из развалин
                    spd = rand.random(0.25f, 1.1f) * (0.7f + size * 0.15f);
                    p.vz = rand.random(0.7f, 1.8f);
                    p.vrot = rand.range(10f);
                }
                p.vx = Mathf.cosDeg(ang) * spd;
                p.vy = Mathf.sinDeg(ang) * spd;
                p.bounce = 0.3f;
                p.lifetime = life * rand.random(0.8f, 1.15f);
            }
        }
    }

    // ---------- камешки от стройки ----------

    static void pebble(float x, float y, float ang, Color c, float scale){
        float s = rand.random(0.8f, 1.7f) * scale;
        Prop p = obtain(PEBBLE, white, s, s * rand.random(0.7f, 1.2f), x, y, rand.random(1f, 2.5f));
        float spd = rand.random(0.35f, 1f);
        p.vx = Mathf.cosDeg(ang) * spd;
        p.vy = Mathf.sinDeg(ang) * spd;
        p.vz = rand.random(0.8f, 1.6f);
        p.vrot = rand.range(14f);
        p.bounce = 0.25f;
        //цвет пола, чуть темнее (крошка в тени), но не чёрная — от пола её отделяет своя тень
        float shade = rand.random(0.7f, 1f);
        p.r = c.r * shade;
        p.g = c.g * shade;
        p.b = c.b * shade;
        //крошка не должна захламлять карту: живёт меньше осколков
        p.lifetime = Math.min(lifeTicks(), 180f) * rand.random(0.6f, 1f);
    }

    // ---------- физика и отрисовка ----------

    static void update(Prop p, float dt){
        if(!p.landed){
            p.vz -= gravity * dt;
            p.z += p.vz * dt;
            float drag = Math.max(0f, 1f - 0.01f * dt);
            p.vx *= drag;
            p.vy *= drag;
            if(p.z <= 0f){
                p.z = 0f;
                Floor f = Vars.world.floorWorld(p.x, p.y);
                if(f != null && f.isLiquid){
                    p.landed = true;
                    p.sinking = true;
                    p.heat = 0f;
                    p.vz = 0f;
                    p.vx *= 0.3f;
                    p.vy *= 0.3f;
                    if(p.kind != PEBBLE) Puffs.splash(p.x, p.y, f, Math.max(p.w, p.h));
                }else if(p.vz < -0.5f){
                    p.vz = -p.vz * p.bounce;
                    p.vx *= 0.6f;
                    p.vy *= 0.6f;
                    p.vrot *= 0.55f;
                }else{
                    p.vz = 0f;
                    p.landed = true;
                }
            }
        }else{
            float fr = Math.max(0f, 1f - p.friction * dt);
            p.vx *= fr;
            p.vy *= fr;
            p.vrot *= fr;
            if(p.sinking) p.sink += dt / sinkTicks;
        }

        p.x += p.vx * dt;
        p.y += p.vy * dt;
        p.rot += p.vrot * dt;
        p.heat = Math.max(0f, p.heat - p.heatDecay * dt);
        p.life += dt;
        if(p.life >= p.lifetime || p.sink >= 1f){
            p.active = false;
            alive--;
        }
    }

    static void draw(){
        if(alive <= 0) return;
        boolean show = FxSettings.on();
        float dt = Vars.state.isPaused() ? 0f : Time.delta;
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(32f);
        boolean lights = Vars.state.rules.lighting;

        for(int i = 0; i < cap; i++){
            Prop p = ring[i];
            if(!p.active) continue;
            if(dt > 0f) update(p, dt);
            if(!p.active || !show || !view.contains(p.x, p.y)) continue;

            float fade = Mathf.clamp((p.lifetime - p.life) / 40f) * (1f - Mathf.clamp(p.sink));
            if(fade <= 0.001f) continue;
            //тонущее ещё и «уходит вглубь» — уменьшается
            float scale = (1f + Math.min(p.z, 60f) / 60f) * (1f - Mathf.clamp(p.sink) * 0.35f);
            float layer = p.landed ? zGround : zAir;
            float w = p.w * scale, h = p.h * scale;

            //тень
            float sh = 0.6f + p.z * 0.5f;
            Draw.z(layer - 0.01f);
            Draw.color(0f, 0f, 0f, 0.38f * fade / (1f + p.z * 0.05f));
            Draw.rect(p.region, p.x - sh, p.y - sh, w, h, p.rot);

            Draw.z(layer);
            Draw.color(p.r, p.g, p.b, fade);
            //раскалённое — с оранжевым отливом, но значок ресурса должен читаться
            if(p.heat > 0.01f) Draw.mixcol(Shards.hot, p.heat * 0.45f);
            Draw.rect(p.region, p.x, p.y, w, h, p.rot);
            Draw.mixcol();
            if(p.item != null && Glow.glows(p.item)){
                Glow.item(p.item, p.x, p.y, w, fade, i);
                Draw.z(layer);
            }

            //свечение раскалённого ресурса
            if(p.heat > 0.02f){
                Draw.z(p.landed ? zGround + 0.01f : zHeat);
                Draw.blend(Blending.additive);
                Draw.color(1f, 1f, 1f, Math.min(1f, p.heat * 0.55f) * fade);
                Draw.mixcol(tmp.set(p.hr, p.hg, p.hb, 1f), 1f);
                Draw.rect(p.region, p.x, p.y, w, h, p.rot);
                Draw.mixcol();
                Draw.blend();

                if(lights && p.kind == ITEM && p.heat > 0.3f && (i % 3) == 0){
                    Drawf.light(p.x, p.y, 14f * p.heat, Shards.hot, 0.6f * p.heat * fade);
                }
            }
        }

        Draw.reset();
        Draw.z(z);
    }
}
