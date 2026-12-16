package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.IntMap;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.blocks.defense.ShockwaveTower;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.distribution.MassDriver;
import mindustry.world.blocks.production.BeamDrill;
import mindustry.world.blocks.production.BurstDrill;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.heat.HeatConductor;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.Separator;
import mindustry.world.blocks.production.SolidPump;
import mindustry.world.blocks.production.WallCrafter;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.units.RepairTower;
import mindustry.world.blocks.units.RepairTurret;

/**
 * Эффекты производства: раз в кадр обходит постройки в кадре и отдаёт плавильни в SmelterFx, буры — в DrillFx,
 * остальные заводы и нагреватели — в PlantFx, генераторы — в PowerFx,
 * нефтяные вышки и гидронасосы — в PumpFx, турели — в TurretFx, масс-катапульты — в DriverFx.
 * Поверх этого (постройка может быть и заводом, и чинимой, и ускоренной): ремонт — RepairFx, ускорение — BoostFx,
 * башни ударной волны — ShockFx, ядра — CoreFx, сжигатели, аккумуляторы, панели и шлак — DecorFx.
 * Здесь же память о каждой постройке (остывание, насыпь вокруг бура, прошлый прогресс — по нему ловится выдача).
 * Только картинка: на игру не влияет.
 */
final class Industry{
    static final class State{
        Building build;
        /** Кадр, когда постройку видели в последний раз. */
        long frame = -10;
        float progress, invert, heat, spoil, flash, cool, emit;
        /** Турели: нагрев ствола 0..1, счётчик выстрелов и времена (когда видели, когда стреляли). */
        float temp, lastSeen, lastShot;
        int shots = -1;
        /** Масс-катапульта: сколько в ней было ресурсов. */
        int items;
        /** Башня ударной волны: где были вражеские пули перед выстрелом. */
        float[] marks;
        int marked;
        /** Ядро: прошлые запасы и ресурс последней вспышки. */
        int[] counts;
        Item item;
        /** Чем топится генератор: между порциями запас пуст, а дым не должен сереть. */
        FireSmoke.Fuel fuel;
    }

    static final IntMap<State> states = new IntMap<>();
    static final Rect view = new Rect();
    static final Cons<Building> visit = Industry::visit;

    static long frame;
    static float smelters, drills, plants, generators, turrets, drivers, dt, time, sweep;
    static float repair, boost, shock, cores, decor;
    /** Пикселей экрана на единицу мира — на дальнем отдалении мелочь не рисуется. */
    static float ppu;
    /** Доля непрерывных частиц: чем больше работающих построек в кадре, тем реже каждая сыплет. */
    static float rate;
    static int active, lastActive;

    /** Свет от эффектов этого прохода: забирает Lights (свой Lights.addFlash отсюда он бы выбросил). */
    static final int maxLights = 96;
    static final float[] lightX = new float[maxLights], lightY = new float[maxLights], lightR = new float[maxLights], lightP = new float[maxLights];
    static final Color[] lightC = new Color[maxLights];
    static int lightCount;

    private Industry(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> {
            states.clear();
            DriverFx.clear();
            ShockFx.clear();
            lightCount = 0;
        });
        Events.on(ResetEvent.class, e -> {
            states.clear();
            DriverFx.clear();
            ShockFx.clear();
            lightCount = 0;
        });
        Events.run(Trigger.update, PumpFx::vanillaPuffs);
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] industry fx", t);
                states.clear();
            }
        });
    }

    static void draw(){
        Haze.count = 0;
        lightCount = 0;
        smelters = Puffs.amount(FxSettings.smelters);
        drills = Puffs.amount(FxSettings.drills);
        plants = Puffs.amount(FxSettings.plants);
        generators = Puffs.amount(FxSettings.generators);
        turrets = Puffs.amount(FxSettings.turretHeat);
        drivers = Puffs.amount(FxSettings.driver);
        repair = Puffs.amount(FxSettings.repair);
        boost = Puffs.amount(FxSettings.boost);
        shock = Puffs.amount(FxSettings.shock);
        cores = Puffs.amount(FxSettings.coreFx);
        decor = Puffs.amount(FxSettings.decor);
        if(Math.max(Math.max(smelters, drills), Math.max(plants, generators)) <= 0f && turrets <= 0f && drivers <= 0f
            && Math.max(Math.max(repair, boost), Math.max(shock, cores)) <= 0f && decor <= 0f) return;
        if(Vars.state.isMenu() || FireSmoke.blocksHidden()) return;
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        time = Time.time;
        frame++;
        ppu = Core.graphics.getWidth() / Core.camera.width;
        rate = Math.min(1f, 40f / Math.max(lastActive, 1));
        active = 0;

        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(48f);
        for(TeamData data : Vars.state.teams.present){
            if(data.buildingTree != null) data.buildingTree.intersect(view, visit);
        }
        if(drivers > 0f) DriverFx.draw(view, drivers);
        if(shock > 0f) ShockFx.draw(view, shock);
        Draw.reset();
        Draw.z(z);
        lastActive = active;

        sweep += dt;
        if(sweep > 600f){
            sweep = 0f;
            var it = states.values();
            while(it.hasNext()){
                State s = it.next();
                if(frame - s.frame > 1800 || !s.build.isValid()) it.remove();
            }
        }
    }

    static void extras(Building b){
        if(repair > 0f){
            if(b.wasRecentlyHealed(RepairFx.after) && seen(b)) RepairFx.block(b, repair);
            if(b instanceof RepairTurret.RepairPointBuild point) RepairFx.point(point, repair);
            else if(b instanceof RepairTower.RepairTowerBuild tower) RepairFx.tower(tower, repair);
        }
        if(boost > 0f && b.timeScale() > 1.01f && seen(b)) BoostFx.block(b, boost);
        if(shock > 0f && b instanceof ShockwaveTower.ShockwaveTowerBuild tower && seen(b)) ShockFx.visit(tower, state(b), shock);
        if(cores > 0f && b instanceof CoreBlock.CoreBuild core && seen(b)) CoreFx.visit(core, state(b), cores);
        if(decor > 0f) DecorFx.visit(b, decor);
    }

    static void light(float x, float y, float r, float power, Color color){
        if(lightCount >= maxLights || power <= 0.02f) return;
        int i = lightCount++;
        lightX[i] = x;
        lightY[i] = y;
        lightR[i] = r;
        lightP[i] = power;
        lightC[i] = color;
    }

    static void lights(){
        for(int i = 0; i < lightCount; i++) Lights.addFlash(lightX[i], lightY[i], lightR[i], lightP[i], lightC[i]);
    }

    static void visit(Building b){
        extras(b);
        if(b instanceof GenericCrafter.GenericCrafterBuild crafter){
            SmelterFx.Kind k = SmelterFx.kind(b.block);
            if(k == null) plant(b);
            else if(smelters > 0f && seen(b)) SmelterFx.visit(crafter, k, state(b));
        }else if(b instanceof Separator.SeparatorBuild || b instanceof HeatConductor.HeatConductorBuild){
            plant(b);
        }else if(b instanceof PowerGenerator.GeneratorBuild generator){
            PowerFx.Kind k = generators > 0f ? PowerFx.kind(b.block) : null;
            if(k != null && seen(b)) PowerFx.visit(generator, k, state(b));
        }else if(b instanceof Turret.TurretBuild turret){
            if(turrets > 0f && seen(b)) TurretFx.visit(turret, state(b), turrets);
        }else if(b instanceof MassDriver.MassDriverBuild driver){
            if(drivers > 0f && seen(b)) DriverFx.visit(driver, state(b), drivers);
        }else if(drills > 0f){
            if(b instanceof BurstDrill.BurstDrillBuild burst){
                if(seen(b)) DrillFx.burstDrill(burst, state(b));
            }else if(b instanceof Drill.DrillBuild drill){
                if(seen(b)) DrillFx.rotary(drill, state(b));
            }else if(b instanceof BeamDrill.BeamDrillBuild beam){
                if(seen(b)) DrillFx.beam(beam, state(b));
            }else if(b instanceof WallCrafter.WallCrafterBuild crusher){
                if(seen(b)) DrillFx.crusher(crusher, state(b));
            }else if(b instanceof SolidPump.SolidPumpBuild pump){
                if(seen(b)) PumpFx.visit(pump, state(b));
            }
        }
    }

    static void plant(Building b){
        PlantFx.Kind k = plants > 0f ? PlantFx.kind(b.block) : null;
        if(k != null && seen(b)) PlantFx.visit(b, k, state(b));
    }

    static boolean seen(Building b){
        return !b.inFogTo(Vars.player.team());
    }

    static State state(Building b){
        State s = states.get(b.id);
        if(s == null || s.build != b){
            s = new State();
            s.build = b;
            states.put(b.id, s);
        }
        return s;
    }

    /** Постройку не видели в прошлом кадре — прошлые значения брать нельзя. Заодно отмечает кадр. */
    static boolean fresh(State s){
        boolean fresh = s.frame < frame - 1;
        s.frame = frame;
        return fresh;
    }

    /** Шанс непрерывного источника за этот кадр: perTick частиц за тик с учётом ползунка и тесноты. */
    static boolean chance(float perTick, float amount){
        return dt > 0f && Mathf.random() < perTick * amount * rate * dt;
    }

    /** Сколько частиц разового выброса. */
    static int count(float base, float amount){
        return Math.round(base * amount * Math.max(rate, 0.35f));
    }
}
