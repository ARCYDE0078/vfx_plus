package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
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
import mindustry.world.blocks.production.BeamDrill;
import mindustry.world.blocks.production.BurstDrill;
import mindustry.world.blocks.production.Drill;
import mindustry.world.blocks.heat.HeatConductor;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.production.GenericCrafter;
import mindustry.world.blocks.production.Separator;
import mindustry.world.blocks.production.SolidPump;
import mindustry.world.blocks.production.WallCrafter;

/**
 * Эффекты производства: раз в кадр обходит постройки в кадре и отдаёт плавильни в SmelterFx, буры — в DrillFx,
 * остальные заводы и нагреватели — в PlantFx, генераторы — в PowerFx,
 * нефтяные вышки и гидронасосы — в PumpFx.
 * Здесь же память о каждой постройке (остывание, насыпь вокруг бура, прошлый прогресс — по нему ловится выдача).
 * Только картинка: на игру не влияет.
 */
final class Industry{
    static final class State{
        Building build;
        /** Кадр, когда постройку видели в последний раз. */
        long frame = -10;
        float progress, invert, heat, spoil, flash, cool, emit;
        /** Чем топится генератор: между порциями запас пуст, а дым не должен сереть. */
        FireSmoke.Fuel fuel;
    }

    static final IntMap<State> states = new IntMap<>();
    static final Rect view = new Rect();
    static final Cons<Building> visit = Industry::visit;

    static long frame;
    static float smelters, drills, plants, generators, dt, time, sweep;
    /** Пикселей экрана на единицу мира — на дальнем отдалении мелочь не рисуется. */
    static float ppu;
    /** Доля непрерывных частиц: чем больше работающих построек в кадре, тем реже каждая сыплет. */
    static float rate;
    static int active, lastActive;

    private Industry(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> states.clear());
        Events.on(ResetEvent.class, e -> states.clear());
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
        smelters = Puffs.amount(FxSettings.smelters);
        drills = Puffs.amount(FxSettings.drills);
        plants = Puffs.amount(FxSettings.plants);
        generators = Puffs.amount(FxSettings.generators);
        if(Math.max(Math.max(smelters, drills), Math.max(plants, generators)) <= 0f) return;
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

    static void visit(Building b){
        if(b instanceof GenericCrafter.GenericCrafterBuild crafter){
            SmelterFx.Kind k = SmelterFx.kind(b.block);
            if(k == null) plant(b);
            else if(smelters > 0f && seen(b)) SmelterFx.visit(crafter, k, state(b));
        }else if(b instanceof Separator.SeparatorBuild || b instanceof HeatConductor.HeatConductorBuild){
            plant(b);
        }else if(b instanceof PowerGenerator.GeneratorBuild generator){
            PowerFx.Kind k = generators > 0f ? PowerFx.kind(b.block) : null;
            if(k != null && seen(b)) PowerFx.visit(generator, k, state(b));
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
