package shadersmod;

import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.struct.IntMap;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.entities.Effect;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;
import mindustry.world.Block;
import mindustry.world.blocks.payloads.PayloadBlock;
import mindustry.world.blocks.units.Reconstructor;
import mindustry.world.blocks.units.UnitAssembler;
import mindustry.world.blocks.units.UnitFactory;

/**
 * Сборка юнитов: заводы, реконструкторы и сборщики Эрекира.
 * <p>
 * Иконка строящегося юнита режется на детали (тем же резаком, что кусает юнитов при гибели в {@link Shards}, только в обратную
 * сторону): детали слетаются к силуэту и «привариваются» — со вспышкой, искрами и толчком света. Сколько деталей на месте,
 * столько юнит и построен: полёт каждой привязан к полосе прогресса, а не ко времени, поэтому при нехватке ресурсов или тока
 * детали зависают в воздухе, а завод дёргается и искрит. У Серпуло деталь приваривает луч с угла завода, у Эрекира
 * её «кристаллизует» ветвистая дуга: деталь прилетает холодным голографическим призраком и остывает до металла.
 * Реконструктор сперва сдирает броню со старого юнита, потом собирает новый и выпускает его кольцом цвета ступени.
 * Сборщик (T4/T5) тянет к юниту лучи от модулей и собирает его в три ступени — каркас, цвет, металл; у T5 финал мощнее.
 * <p>
 * Ванильный рисунок сборки (затенение «проявления») не трогается — всё кладётся поверх, поэтому F2, чужие моды и текстуры
 * юнитов работают как раньше. Это только картинка: звука нет, а настоящее дрожание блока невозможно без вмешательства в его
 * отрисовку — вместо него короткие встряски камеры при посадке крупных деталей и едва заметное «марево» поверх блока.
 */
final class AssembleFx{
    /**
     * Высоты деталей зависят от постройки (process() ставит их перед рисованием).
     * Завод и реконструктор: ванильный юнит лежит на blockOver, а крышка-topRegion — на blockOver+0.1, поэтому детали
     * на blockOver+0.05 оказываются ВНУТРИ завода: видны только в его окне, как настоящий юнит. Свечение шва на деталях
     * (zHeat) тоже внутри: на zGlow оно бы проступало силуэтом поверх крышки.
     * Сборщик: зона сборки лежит вне блока, ванильный призрак там на blockOver+0.2 — детали над ним.
     */
    static float zBody = Layer.blockOver + 0.05f;
    static float zShadow = Layer.blockOver + 0.03f;
    static float zHeat = Layer.blockOver + 0.065f;
    /** Свечение: внутри окна PostFx — получает bloom. Мягкие пятна — на zGlow, всё атласное (линии, куски) — выше на Grit.over. */
    static final float zGlow = Layer.bullet + 0.3f;
    /** Запас вокруг экрана: зона сборки у сборщика уходит от блока на ~100 пикселей, у юнита до 40 в сторону. */
    static final float reach = 160f;

    static final int NONE = 0, FACTORY = 1, RECON = 2, ASSEMBLER = 3;

    /** Цвета: у Серпуло — тёплая сварка, у Эрекира — холодная кристаллизация с оранжевыми искрами. */
    static final class Style{
        float br, bg, bb;
        float wr, wg, wb;
        float sr, sg, sb;
    }

    static final Style serpulo = new Style(), erekir = new Style();
    /** Цвета колец реконструкторов по ступени (размер 3, 5, 7, 9). */
    static final float[][] tierColors = {{0.45f, 0.85f, 1f}, {1f, 0.85f, 0.38f}, {0.85f, 0.52f, 1f}, {1f, 0.5f, 0.38f}};

    static{
        serpulo.br = 1f; serpulo.bg = 0.82f; serpulo.bb = 0.5f;
        serpulo.wr = 1f; serpulo.wg = 0.62f; serpulo.wb = 0.25f;
        serpulo.sr = 1f; serpulo.sg = 0.8f; serpulo.sb = 0.45f;
        erekir.br = 0.55f; erekir.bg = 0.92f; erekir.bb = 1f;
        erekir.wr = 0.35f; erekir.wg = 0.82f; erekir.wb = 1f;
        erekir.sr = 1f; erekir.sg = 0.62f; erekir.sb = 0.25f;
    }

    /** Одна деталь: кусок иконки (центр — в координатах иконки без поворота) и её очередь посадки (0 — первая). */
    static final class Part{
        Shards.Shard s;
        float lx, ly, size;
        int rank;
        /** Швы с уже севшими деталями: отрезки (x1,y1,x2,y2) в координатах иконки; null — швов нет (деталь-осколок). */
        float[] seams;
    }

    static final class Cut{
        Part[] parts;
        float w, h;
    }

    /** Состояние одной постройки: хватает на то, чтобы ловить события посадки/выпуска и гасить свечение по затуханию. */
    static final class State{
        int seen;
        int kind;
        boolean erekir, heavy;
        int tier;
        UnitType type, oldType;
        Cut cut, oldCut;
        float[] glow = new float[24];
        float lastP = -1f;
        /** Поза последнего активного кадра — по ней рисуется выпуск, когда постройка уже перестала быть «в работе». */
        float cx, cy, rot, half, ex, ey, total;
        float live, flick, flickTarget;
        float tipX, tipY, tipA;
        int head;
        int stage;
        float stageFlash, relT;
        float phase = Mathf.random(1000f);
        float sparkT, ventT, exhaustT, stallT, beamT;
        float[] moduleX = new float[8], moduleY = new float[8];
        int moduleN;
        /** Блоки сборщика, где «делаются» детали: 0 — сам сборщик, дальше модули. Центр, куда смотрит грань (в сторону зоны), полуразмер. */
        float[] srcX = new float[9], srcY = new float[9], srcFx = new float[9], srcFy = new float[9], srcHalf = new float[9];
        int srcN;
        /** Идущие сварные швы: по 6 чисел (x1,y1,x2,y2 в координатах иконки, возраст, время прохода горелки), не больше SEAMS. */
        float[] sm = new float[SEAMS * 6];
        int smN;
    }

    static final int SEAMS = 40;
    /** Полёт одной детали (тики) и его доля, которую деталь «печатается» в углу, не двигаясь. */
    static final float FLIGHT_TICKS = 75f, PRINT = 0.25f;
    /** У сборщика деталь дольше «делается» в блоке: доля полёта, пока она растёт внутри и ещё не двигается. */
    static final float MAKE = 0.32f;
    /** Доля «печати» текущей постройки (PRINT или MAKE): ставит process(). */
    static float prt = PRINT;
    /** Остывший шов держится ещё HOLD тиков и затем гаснет за FADE тиков (потом его запись удаляется). */
    static final float SEAM_HOLD = 60f, SEAM_FADE = 150f;

    static final ObjectIntMap<Block> kinds = new ObjectIntMap<>();
    static final ObjectMap<UnitType, Cut> cuts = new ObjectMap<>();
    static final IntMap<State> states = new IntMap<>();
    static final Rect view = new Rect();
    static final Rand arcRand = new Rand();
    static final Vec2 tmp = new Vec2();
    static final Color lightC = new Color();
    static final Color flashC = new Color();

    static int frame;
    static float amount, dt, sweep, ppu;
    static boolean lights;
    static TextureRegion soft;
    /** Свободные поля текущего кадра (чтобы не тащить десяток параметров через функции). */
    static float cosR, sinR;

    static final Cons<Building> visit = AssembleFx::visit;

    private AssembleFx(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> states.clear());
        Events.on(ResetEvent.class, e -> states.clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] assemble fx", t);
                states.clear();
            }
        });
    }

    static void draw(){
        amount = Puffs.amount(FxSettings.assemble);
        if(amount <= 0f) return;
        if(Vars.state.isMenu() || FireSmoke.blocksHidden()) return;
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        frame++;
        soft = Puffs.soft();
        lights = Vars.state.rules.lighting;
        ppu = arc.Core.graphics.getWidth() / arc.Core.camera.width;

        float zPrev = Draw.z();
        arc.Core.camera.bounds(view);
        view.grow(reach);
        for(TeamData data : Vars.state.teams.present){
            if(data.buildingTree != null) data.buildingTree.intersect(view, visit);
        }
        Draw.blend();
        Draw.reset();
        Draw.z(zPrev);

        sweep += dt;
        if(sweep > 600f){
            sweep = 0f;
            var it = states.values();
            while(it.hasNext()){
                if(frame - it.next().seen > 1800) it.remove();
            }
        }
    }

    static int kindOf(Block b){
        int k = kinds.get(b, -1);
        if(k < 0){
            k = b instanceof UnitFactory ? FACTORY : b instanceof Reconstructor ? RECON : b instanceof UnitAssembler ? ASSEMBLER : NONE;
            kinds.put(b, k);
        }
        return k;
    }

    // ---------- детали юнита ----------

    /** Детали типа юнита: режутся один раз и кэшируются. null — иконки/масок пока нет. */
    static Cut cutFor(UnitType t){
        Cut c = cuts.get(t);
        if(c != null) return c;
        TextureRegion r = t.fullIcon;
        if(r == null || !r.found()) return null;
        byte[] mask = IconMask.get(r);
        //маски строятся один раз после загрузки; до этого резать по эллипсу нельзя — детали вышли бы пустыми
        if(mask == null && IconMask.masks.size == 0) return null;

        //основной путь: ровные прямоугольные детали (корпус, оружие), у каждого юнита свой разрез
        try{
            c = UnitCut.build(t);
        }catch(Throwable e){
            arc.util.Log.err("[VFX+] unit cut " + t.name, e);
            c = null;
        }
        if(c != null){
            cuts.put(t, c);
            int sg = 0;
            for(Part q : c.parts) if(q.seams != null) sg += q.seams.length / 4;
            arc.util.Log.info("[VFX+] unit cut @: @ parts, @ seam segments", t.name, c.parts.length, sg);
            return c;
        }

        //запасной путь (нет маски/разрез не вышел): осколки
        int n = Mathf.clamp(Math.round(4f + t.hitSize * 0.45f), 6, 20);
        Seq<Shards.Shard> out = new Seq<>();
        Shards.capture = out;
        Shards.Style prev = Shards.cur;
        Shards.cur = Shards.std;
        try{
            TextureRegion cell = IconMask.cells.get(t);
            Shards.shatter(r, mask, true, cell, cell == null ? null : IconMask.cellMasks.get(t), Color.white,
                0f, 0f, 0f, n, 0, 1f, 0f, 0f, 0f, 0f);
        }finally{
            Shards.capture = null;
            Shards.cur = prev;
        }
        c = new Cut();
        c.w = r.width * r.scl();
        c.h = r.height * r.scl();
        if(out.size == 0){
            c.parts = new Part[0];
            cuts.put(t, c);
            return c;
        }
        //очередь: от середины к краям — сначала корпус, потом всё, что к нему крепится (оружие, ноги, крылья)
        Rand rng = new Rand(t.id * 7919L + 13);
        Part[] ps = new Part[Math.min(out.size, 24)];
        float[] key = new float[ps.length];
        float maxD = 0.001f;
        for(int i = 0; i < ps.length; i++){
            Part p = new Part();
            p.s = out.get(i);
            p.lx = p.s.x;
            p.ly = p.s.y;
            p.size = p.s.size;
            ps[i] = p;
            maxD = Math.max(maxD, Mathf.len(p.lx, p.ly));
        }
        for(int i = 0; i < ps.length; i++) key[i] = Mathf.len(ps[i].lx, ps[i].ly) + rng.random(0.18f) * maxD;
        //сортировка вставками: деталей меньше двух десятков
        for(int i = 1; i < ps.length; i++){
            Part p = ps[i];
            float k = key[i];
            int j = i - 1;
            while(j >= 0 && key[j] > k){
                ps[j + 1] = ps[j];
                key[j + 1] = key[j];
                j--;
            }
            ps[j + 1] = p;
            key[j + 1] = k;
        }
        for(int i = 0; i < ps.length; i++) ps[i].rank = i;
        c.parts = ps;
        cuts.put(t, c);
        return c;
    }

    // ---------- обход ----------

    static void visit(Building b){
        int kind = kindOf(b.block);
        if(kind == NONE || b.isPayload() || b.team == mindustry.game.Team.derelict) return;
        if(b.inFogTo(Vars.player.team())) return;
        try{
            process(b, kind);
        }catch(Throwable t){
            arc.util.Log.err("[VFX+] assemble fx build", t);
            states.remove(b.id);
        }
    }

    static void process(Building b, int kind){
        UnitType type = null, oldType = null;
        float p = 0f, total = 1f, cx = b.x, cy = b.y, rot = b.rotdeg() - 90f, live = 0f;
        boolean active = false, heavy = false, stuck = false;
        int tier = 0;

        switch(kind){
            case FACTORY -> {
                UnitFactory.UnitFactoryBuild f = (UnitFactory.UnitFactoryBuild)b;
                UnitFactory fb = (UnitFactory)b.block;
                if(f.currentPlan >= 0 && f.currentPlan < fb.plans.size && f.payload == null){
                    UnitFactory.UnitPlan plan = fb.plans.get(f.currentPlan);
                    type = plan.unit;
                    total = Math.max(1f, plan.time);
                    p = f.progress / total;
                    active = p > 0.002f && p < 1.5f;
                }
                live = f.speedScl;
                stuck = f.efficiency <= 0.001f;
            }
            case RECON -> {
                Reconstructor.ReconstructorBuild r = (Reconstructor.ReconstructorBuild)b;
                Reconstructor rb = (Reconstructor)b.block;
                if(r.payload != null && r.constructing() && r.hasArrived()){
                    oldType = r.payload.unit.type;
                    type = r.upgrade(oldType);
                    total = Math.max(1f, rb.constructTime);
                    p = r.progress / total;
                    rot = r.payload.rotation() - 90f;
                    active = type != null && p > 0.002f && p < 1.5f;
                }
                tier = Mathf.clamp((rb.size - 3) / 2, 0, 3);
                live = r.speedScl;
                stuck = r.efficiency <= 0.001f;
            }
            default -> {
                UnitAssembler.UnitAssemblerBuild a = (UnitAssembler.UnitAssemblerBuild)b;
                UnitAssembler.AssemblerUnitPlan plan = a.plan();
                type = plan.unit;
                total = Math.max(1f, plan.time);
                p = a.progress;
                Vec2 sp = a.getUnitSpawn();
                cx = sp.x;
                cy = sp.y;
                active = p > 0.002f && p < 1.5f;
                heavy = a.currentTier >= 1;
                live = a.warmup;
                stuck = a.wasOccupied || a.warmup < 0.03f;
            }
        }

        prt = kind == ASSEMBLER ? MAKE : PRINT;
        //детали завода — внутри него (под крышкой), детали сборщика — над призраком в открытой зоне
        boolean inside = kind != ASSEMBLER;
        zBody = Layer.blockOver + (inside ? 0.05f : 0.25f);
        zShadow = Layer.blockOver + (inside ? 0.03f : 0.2f);
        zHeat = inside ? Layer.blockOver + 0.065f : zGlow + Grit.over;

        State st = states.get(b.id);
        if(st == null){
            st = new State();
            st.kind = kind;
            states.put(b.id, st);
        }
        st.seen = frame;
        PayloadBlock pb = (PayloadBlock)b.block;
        st.erekir = kind == ASSEMBLER || "-dark".equals(pb.regionSuffix);
        st.heavy = heavy;
        st.tier = tier;
        Style sty = st.erekir ? erekir : serpulo;

        //выпуск: был почти готов — и вдруг прогресс упал или сборка закончилась
        if(st.lastP > 0.7f && (!active || p < st.lastP - 0.4f)){
            release(b, st, sty);
            st.lastP = -1f;
        }

        float half = b.block.size * 4f;
        st.half = half;
        if(!active){
            st.lastP = -1f;
            st.live = Mathf.lerp(st.live, 0f, 0.1f * dt);
            tail(b, st, sty);
            return;
        }

        if(st.type != type || st.oldType != oldType){
            st.type = type;
            st.oldType = oldType;
            st.cut = cutFor(type);
            st.oldCut = oldType == null ? null : cutFor(oldType);
            st.lastP = -1f;
            java.util.Arrays.fill(st.glow, 0f);
            st.smN = 0;
            st.stage = 0;
        }
        if(st.cut == null) st.cut = cutFor(type);
        if(oldType != null && st.oldCut == null) st.oldCut = cutFor(oldType);

        st.cx = cx;
        st.cy = cy;
        st.rot = rot;
        st.total = total;
        cosR = Mathf.cosDeg(rot);
        sinR = Mathf.sinDeg(rot);
        if(kind == ASSEMBLER){
            UnitAssembler.UnitAssemblerBuild a = (UnitAssembler.UnitAssemblerBuild)b;
            st.moduleN = Math.min(8, a.modules.size);
            for(int i = 0; i < st.moduleN; i++){
                st.moduleX[i] = a.modules.get(i).x;
                st.moduleY[i] = a.modules.get(i).y;
            }
            //где делаются детали: сам сборщик и его модули; грань, из которой деталь вылезает, — та, что смотрит в зону
            st.srcN = 1 + st.moduleN;
            for(int i = 0; i < st.srcN; i++){
                Building sb = i == 0 ? b : a.modules.get(i - 1);
                float sx = sb.x, sy = sb.y;
                float dx = cx - sx, dy = cy - sy;
                boolean alongX = Math.abs(dx) >= Math.abs(dy);
                st.srcX[i] = sx;
                st.srcY[i] = sy;
                st.srcFx[i] = alongX ? Math.signum(dx) : 0f;
                st.srcFy[i] = alongX ? 0f : Math.signum(dy);
                st.srcHalf[i] = sb.block.size * 4f;
            }
        }

        //сброс при откате прогресса (смена плана, рестарт): детали «рассыпаются» молча
        if(st.lastP >= 0f && p < st.lastP - 0.02f){
            st.lastP = -1f;
            java.util.Arrays.fill(st.glow, 0f);
            st.smN = 0;
            st.stage = 0;
        }
        boolean first = st.lastP < 0f;
        float lastP = first ? p : st.lastP;
        //скачок прогресса (загрузка, чит, команда) и пауза — молча, без залпа посадок: на паузе свечения не затухают
        boolean jump = p - lastP > 0.3f || Vars.state.isPaused();

        //нехватка: завод стоит (нет ресурсов/тока) или тока на всех не хватает
        boolean choke = b.power != null && b.power.status < 0.97f && b.shouldConsume();
        float stall = stuck ? 1f : choke ? 1f - b.power.status : 0f;
        st.live = Mathf.lerp(st.live, Mathf.clamp(live), 0.12f * dt);
        living(b, st, sty, stall, active);

        //события посадки
        Cut cut = st.cut;
        float flight = 0f;
        if(cut != null && cut.parts.length > 0){
            int n = cut.parts.length;
            flight = Mathf.clamp(FLIGHT_TICKS / total, 1f / n, 0.28f);
            for(int i = 0; i < n; i++){
                float tl = landAt(i, n, flight);
                float ts = tl - flight;
                //начало печати в углу (на самом первом кадре — для первой детали)
                boolean began = first ? p >= ts && p < ts + 0.004f : lastP < ts && p >= ts;
                if(began && !jump) printStart(b, st, sty, cut.parts[i], i, cx, cy);
                if(!first && !jump && lastP < tl && p >= tl) land(b, st, sty, cut.parts[i], i, cx, cy);
            }
        }

        //ступени сборщика: каркас → цвет → металл
        if(kind == ASSEMBLER){
            int stage = p < 0.33f ? 0 : p < 0.66f ? 1 : 2;
            if(stage > st.stage && !first && !jump){
                st.stageFlash = 1f;
                stageBurst(b, st, sty, stage, cx, cy);
            }
            st.stage = stage;
        }

        if(cut != null && cut.parts.length > 0){
            drawParts(b, st, sty, cut, p, flight, stall);
            if(oldType != null && st.oldCut != null) drawOld(b, st, sty, st.oldCut, p);
        }
        if(kind == ASSEMBLER) assemblerRig(b, st, sty, p, stall);
        else if(st.erekir) scan(b, st, sty, p, stall);

        st.lastP = p;
        tail(b, st, sty);
    }

    /** Порог прогресса, на котором деталь rank садится на место. Первая — не раньше, чем кончится её полёт. */
    static float landAt(int rank, int n, float flight){
        float lo = Math.min(flight, 0.4f), hi = 0.94f;
        return n <= 1 ? hi : lo + (hi - lo) * rank / (n - 1f);
    }

    // ---------- «живой» цех ----------

    /** Свечение изнутри и марево над блоком; при нехватке — мерцание и искры. */
    static void living(Building b, State st, Style sty, float stall, boolean active){
        float live = st.live;
        if(live < 0.02f && stall < 0.02f) return;
        //целевая яркость: при нехватке рывками гаснет и вспыхивает
        if(stall > 0.02f){
            if(Mathf.chance((0.12f + 0.2f * stall) * dt)) st.flickTarget = Mathf.chance(0.5f) ? Mathf.random(0.05f, 0.4f) : 1f;
        }else{
            st.flickTarget = 1f;
        }
        st.flick = Mathf.lerp(st.flick, st.flickTarget, 0.35f * dt);
        float f = st.flick * (0.88f + 0.12f * Mathf.sin(Time.time * 0.11f + st.phase));
        float size = b.block.size * 8f;
        float a = Mathf.clamp(live) * f * Math.min(1f, amount);

        Draw.blend(Blending.additive);
        Draw.z(zGlow);
        Draw.color(sty.wr, sty.wg, sty.wb, 0.17f * a);
        Draw.rect(soft, b.x, b.y, size * 1.25f, size * 1.25f);
        Draw.color(Math.min(1f, sty.wr + 0.3f), Math.min(1f, sty.wg + 0.3f), Math.min(1f, sty.wb + 0.3f), 0.07f * a);
        Draw.rect(soft, b.x, b.y, size * 0.75f, size * 0.75f);

        //марево: едва заметное двоение блока — как будто он слегка дрожит (настоящее дрожание без хука отрисовки невозможно)
        if(amount >= 0.45f && a > 0.05f){
            float k = 0.35f + 0.25f * (b.block.size >= 5 ? 1f : 0f) + stall * 0.5f;
            float jx = Mathf.range(0.5f * k), jy = Mathf.range(0.5f * k);
            Draw.z(zGlow + Grit.over);
            Draw.color(1f, 0.95f, 0.85f, 0.045f * a);
            Draw.rect(b.block.region, b.x + jx, b.y + jy);
        }
        Draw.blend();
        Draw.reset();

        if(lights) Drawf.light(b.x, b.y, size * 2.3f, lightC.set(sty.wr, sty.wg, sty.wb, 1f), 0.45f * a);

        //искры по краю: сварочный «гул» цеха; при нехватке — красные, чаще
        st.ventT -= dt;
        if(st.ventT <= 0f){
            float rate = (stall > 0.02f ? 18f : 46f) / Math.max(0.2f, amount);
            st.ventT = rate * Mathf.random(0.6f, 1.4f);
            if(live > 0.3f || stall > 0.02f){
                float ang = Mathf.random(360f), r = b.block.size * 4f * 0.95f;
                float x = b.x + Mathf.cosDeg(ang) * r, y = b.y + Mathf.sinDeg(ang) * r;
                if(stall > 0.02f){
                    Grit.spark(x, y, ang + Mathf.range(40f), Mathf.random(0.8f, 2f), Mathf.random(14f, 26f), 3.5f, 1f, 0.38f, 0.18f);
                }else{
                    Grit.spark(x, y, ang + Mathf.range(50f), Mathf.random(0.6f, 1.6f), Mathf.random(12f, 22f), 3f, sty.sr, sty.sg, sty.sb);
                }
            }
        }
    }

    // ---------- посадка детали ----------

    static void worldPos(Part p, float cx, float cy){
        tmp.set(cx + p.lx * cosR - p.ly * sinR, cy + p.lx * sinR + p.ly * cosR);
    }

    static void wxy(float lx, float ly, float cx, float cy){
        tmp.set(cx + lx * cosR - ly * sinR, cy + lx * sinR + ly * cosR);
    }

    static void land(Building b, State st, Style sty, Part pt, int i, float cx, float cy){
        if(i < st.glow.length) st.glow[i] = 1f;
        worldPos(pt, cx, cy);
        float x = tmp.x, y = tmp.y;
        st.tipX = x;
        st.tipY = y;
        st.tipA = 1f;
        st.head++;
        float big = Mathf.clamp(pt.size / 8f, 0.4f, 2.2f);
        //шов: горелка пройдёт по стыку с уже севшими деталями (рисует seams()), искры первого касания — по шву
        float[] sg = pt.seams;
        if(sg != null){
            int segs = sg.length / 4;
            for(int k = 0; k < segs && st.smN < SEAMS; k++){
                int o = st.smN * 6;
                float len = Mathf.dst(sg[k * 4], sg[k * 4 + 1], sg[k * 4 + 2], sg[k * 4 + 3]);
                st.sm[o] = sg[k * 4];
                st.sm[o + 1] = sg[k * 4 + 1];
                st.sm[o + 2] = sg[k * 4 + 2];
                st.sm[o + 3] = sg[k * 4 + 3];
                st.sm[o + 4] = 0f;
                st.sm[o + 5] = Mathf.clamp(len * 0.9f + 8f, 10f, 30f);
                st.smN++;
            }
        }
        int sparks = Math.max(2, Math.round((st.erekir ? 5 : 7) * amount * (0.7f + 0.5f * big)));
        for(int k = 0; k < sparks; k++){
            float sx = x, sy = y;
            if(sg != null){
                int q = Mathf.random(sg.length / 4 - 1) * 4;
                float f = Mathf.random();
                wxy(Mathf.lerp(sg[q], sg[q + 2], f), Mathf.lerp(sg[q + 1], sg[q + 3], f), cx, cy);
                sx = tmp.x;
                sy = tmp.y;
            }
            Grit.spark(sx, sy, Mathf.random(360f), Mathf.random(1f, 3.2f), Mathf.random(16f, 30f), Mathf.random(3f, 5.5f), sty.sr, sty.sg, sty.sb);
        }
        Grit.glow(x, y, 2f + big * 2f, 7f + big * 6f, 14f, sty.wr, sty.wg, sty.wb, 0.6f);
        if(big > 0.9f) Grit.ripple(x, y, 1.5f, 5f + big * 5f, 0.9f, 16f, Grit.zGlow, sty.br, sty.bg, sty.bb, 0.55f);
        flashC.set(sty.wr, sty.wg, sty.wb, 1f);
        Lights.addFlash(x, y, 16f + big * 12f, 0.5f, flashC);
        if(big > 0.8f || st.heavy) Effect.shake(0.25f * big * (st.heavy ? 2f : 1f), 5f, x, y);
    }

    // ---------- рисование деталей ----------

    static void drawParts(Building b, State st, Style sty, Cut cut, float p, float flight, float stall){
        int n = cut.parts.length;
        float time = Time.time;
        boolean assembler = st.kind == ASSEMBLER;
        //ступень сборщика → доли «каркас/цвет/металл»
        float colK = assembler ? Mathf.clamp((p - 0.30f) / 0.08f) : 1f;
        float metK = assembler ? Mathf.clamp((p - 0.63f) / 0.08f) : 1f;
        float tr = b.team.color.r, tg = b.team.color.g, tb = b.team.color.b;
        float wireA = assembler ? 1f - colK : 0f;
        //вспышка при смене ступени
        st.stageFlash = Math.max(0f, st.stageFlash - dt / 16f);

        int guardNear = -1;
        float nearT = 0f;
        for(int i = 0; i < n; i++){
            Part pt = cut.parts[i];
            float tl = landAt(i, n, flight);
            float t = (p - (tl - flight)) / flight;
            if(t <= 0f) continue;
            worldPos(pt, st.cx, st.cy);
            float tx = tmp.x, ty = tmp.y;
            float g = i < st.glow.length ? st.glow[i] : 0f;
            if(i < st.glow.length && dt > 0f) st.glow[i] = Math.max(0f, g - dt / (st.erekir ? 55f : 42f));

            if(t >= 1f){
                landed(pt, st, sty, tx, ty, g, wireA, colK, metK, tr, tg, tb, stall, i);
                if(st.stageFlash > 0.01f) glowSil(pt, tx, ty, st.rot, 1f, sty.br, sty.bg, sty.bb, 0.55f * st.stageFlash);
            }else{
                flying(pt, st, sty, i, t, tx, ty, stall, wireA, tr, tg, tb, time);
                if(t > nearT){
                    nearT = t;
                    guardNear = i;
                }
            }
        }

        //луч/дуга головки включается только на подлёте к посадке (деталь стартует из дальнего угла — луч через весь блок
        //закрывал бы собой ровный путь); потом — за горелкой по шву
        if(guardNear >= 0 && nearT > BEAM_FROM){
            Part pt = cut.parts[guardNear];
            flightPos(pt, st, guardNear, nearT);
            float ka = Mathf.clamp((nearT - BEAM_FROM) / 0.12f);
            st.tipX = Mathf.lerp(st.tipX, tmp.x, 0.5f);
            st.tipY = Mathf.lerp(st.tipY, tmp.y, 0.5f);
            st.tipA = Math.max(st.tipA, (0.55f + 0.45f * nearT) * ka);
        }
        seams(st, sty);
        if(st.tipA > 0.02f){
            weldRig(b, st, sty, stall);
            st.tipA = Math.max(0f, st.tipA - dt / 28f);
        }
    }

    /**
     * Сварка по шву: горелка бежит от начала к концу стыка, за ней остаётся раскалённая линия (белая → цвет сварки → гаснет).
     * Горелка же тянет за собой луч головки (tip), так что видно, что деталь именно приваривают.
     */
    static void seams(State st, Style sty){
        if(st.smN == 0) return;
        float cool = 55f;
        float k = Math.min(1f, amount + 0.3f);
        int w = 0;
        boolean torch = false;
        for(int q = 0; q < st.smN; q++){
            int o = q * 6;
            float age = st.sm[o + 4] += dt;
            float run = st.sm[o + 5];
            //шов остыл, подержался и «зарос» — запись удаляется, место освобождается под новые
            if(age >= run + cool + SEAM_HOLD + SEAM_FADE) continue;
            if(w != q) System.arraycopy(st.sm, o, st.sm, w * 6, 6);
            w++;
            wxy(st.sm[o], st.sm[o + 1], st.cx, st.cy);
            float x1 = tmp.x, y1 = tmp.y;
            wxy(st.sm[o + 2], st.sm[o + 3], st.cx, st.cy);
            float x2 = tmp.x, y2 = tmp.y;
            float u = Mathf.clamp(age / run);
            int n = Mathf.clamp((int)Math.ceil(Mathf.dst(x1, y1, x2, y2) / 2.5f), 1, 10);

            //остывший шов ненадолго остаётся тёмной строчкой, потом она тает: видно, где деталь только что приварили
            float fade = 1f - Mathf.clamp((age - run - cool - SEAM_HOLD) / SEAM_FADE);
            if(u > 0f){
                Draw.blend();
                Draw.z(zBody + 0.003f);
                Draw.color(0.1f, 0.08f, 0.08f, 0.34f * Mathf.clamp(age / (run + cool)) * fade * fade * k);
                Lines.stroke(0.7f);
                Lines.line(x1, y1, Mathf.lerp(x1, x2, u), Mathf.lerp(y1, y2, u));
            }
            Draw.blend(Blending.additive);
            Draw.z(zHeat);
            for(int m = 0; m < n; m++){
                float f0 = m / (float)n, f1 = Math.min((m + 1f) / n, u);
                if(f1 <= f0) break;
                float heat = 1f - (age - (f0 + f1) * 0.5f * run) / cool;
                heat = Mathf.clamp(heat);
                if(heat < 0.02f) continue;
                float ax = Mathf.lerp(x1, x2, f0), ay = Mathf.lerp(y1, y2, f0), bx = Mathf.lerp(x1, x2, f1), by = Mathf.lerp(y1, y2, f1);
                Draw.color(sty.wr, sty.wg, sty.wb, 0.45f * heat * heat * k);
                Lines.stroke(2.8f);
                Lines.line(ax, ay, bx, by);
                float wh = heat * heat;
                Draw.color(Mathf.lerp(sty.wr, 1f, wh), Mathf.lerp(sty.wg, 0.97f, wh), Mathf.lerp(sty.wb, 0.88f, wh), 0.9f * heat * k);
                Lines.stroke(1.3f);
                Lines.line(ax, ay, bx, by);
            }
            if(u < 1f){
                float tx = Mathf.lerp(x1, x2, u), ty = Mathf.lerp(y1, y2, u);
                Draw.z(zGlow + Grit.over);
                Draw.color(1f, 0.95f, 0.8f, 0.9f * k);
                Draw.rect(soft, tx, ty, 7f, 7f);
                Draw.color(sty.wr, sty.wg, sty.wb, 0.55f * k);
                Draw.rect(soft, tx, ty, 13f, 13f);
                if(lights) Drawf.light(tx, ty, 22f, lightC.set(sty.wr, sty.wg, sty.wb, 1f), 0.5f * k);
                if(dt > 0f && Mathf.chance(0.7f * dt * amount)){
                    Grit.spark(tx, ty, Mathf.random(360f), Mathf.random(0.8f, 2.2f), Mathf.random(10f, 20f), 2.6f, sty.sr, sty.sg, sty.sb);
                }
                //луч головки следит за горелкой
                if(!torch){
                    torch = true;
                    st.tipX = tx;
                    st.tipY = ty;
                    st.tipA = 1f;
                }
            }
        }
        st.smN = w;
        Draw.blend();
        Draw.reset();
    }

    /** Доля пути после печати: ровный разгон и торможение вдоль всего пути (на изломе деталь не останавливается). */
    static float travel(float t){
        float m = Mathf.clamp((t - prt) / (1f - prt));
        return m * m * (3f - 2f * m);
    }

    /** Угол печати детали (результат в corner): ближайший к месту посадки угол блока, у сборщика — угол зоны сборки. */
    static final Vec2 corner = new Vec2();
    /** Блок-источник текущей детали сборщика (cornerOf): центр, направление выхода (ось мира) и полуразмер. */
    static float curX, curY, curFx, curFy, curHalf;

    static void cornerOf(Part pt, State st, int i, float tx, float ty){
        float dx = tx - st.cx, dy = ty - st.cy;
        //деталь точно по оси (корпус) — угол по очереди, чтобы не печатать всё в одном
        float sx = dx > 1.5f ? 1f : dx < -1.5f ? -1f : (i & 1) == 0 ? 1f : -1f;
        float sy = dy > 1.5f ? 1f : dy < -1.5f ? -1f : (i & 2) == 0 ? 1f : -1f;
        float lx, ly;
        if(st.kind == ASSEMBLER){
            //деталь делается в блоке (сборщик или модуль): старт — центр блока, выход — через грань, что смотрит в зону
            int si = i % Math.max(1, st.srcN);
            curX = st.srcX[si];
            curY = st.srcY[si];
            curFx = st.srcFx[si];
            curFy = st.srcFy[si];
            curHalf = st.srcHalf[si];
            corner.set(curX, curY);
            return;
        }else{
            //внутри стенок своего блока, а не снаружи: снаружи деталь оказалась бы под крышкой соседа (реконструктор
            //рядом с заводом) и вылезала бы «из-за него»
            float lim = limOf(st, pt, START_SCALE);
            lx = Math.max(lim, Math.abs(dx));
            ly = Math.max(lim, Math.abs(dy));
        }
        corner.set(st.cx + sx * lx, st.cy + sy * ly);
    }

    /** Масштаб детали к концу печати (в начале пути): дальше растёт до 1 к посадке, угол выбран под него. */
    static final float START_SCALE = 0.7f;

    /** С какой доли полёта к месту посадки включается луч сварочной головки. */
    static final float BEAM_FROM = 0.8f;

    /** Масштаб детали на доле полёта t: вырастает из точки при печати, затем «наливается» до натурального размера. */
    static float flightScale(float t){
        float pr = Mathf.clamp(t / prt);
        return (0.3f + 0.7f * pr * pr * (3f - 2f * pr)) * (START_SCALE + (1f - START_SCALE) * travel(t));
    }

    /** Путь детали: угол печати, излом и признак «уже на втором плече» (для следа). */
    static float pathSx, pathSy, pathMx, pathMy;
    static boolean pathLeg2;

    /**
     * Точка летящей детали: из угла печати ровно вдоль одной оси мира, затем вдоль другой — без диагоналей и дуг
     * (сначала длинное плечо, потом короткое). Результат в tmp.
     */
    static void flightPos(Part pt, State st, int i, float t){
        worldPos(pt, st.cx, st.cy);
        float tx = tmp.x, ty = tmp.y;
        cornerOf(pt, st, i, tx, ty);
        float sx = corner.x, sy = corner.y;
        float adx = Math.abs(tx - sx), ady = Math.abs(ty - sy);
        //у сборщика сначала вперёд — через грань блока, потом вдоль зоны; у заводов — длинное плечо
        boolean xFirst = st.kind == ASSEMBLER ? Math.abs(curFx) > 0.5f : adx >= ady;
        float mx = xFirst ? tx : sx, my = xFirst ? sy : ty;
        float l1 = xFirst ? adx : ady, l2 = xFirst ? ady : adx;
        float d = travel(t) * (l1 + l2);
        pathSx = sx;
        pathSy = sy;
        pathMx = mx;
        pathMy = my;
        pathLeg2 = d > l1;
        if(d <= l1){
            float f = l1 > 0.001f ? d / l1 : 1f;
            tmp.set(Mathf.lerp(sx, mx, f), Mathf.lerp(sy, my, f));
        }else{
            float f = l2 > 0.001f ? (d - l1) / l2 : 1f;
            tmp.set(Mathf.lerp(mx, tx, f), Mathf.lerp(my, ty, f));
        }
        keepInside(st, pt, flightScale(t), tx, ty);
    }

    /** Насколько центр детали может отойти от центра блока по каждой оси: деталь целиком внутри стенок. */
    static float limOf(State st, Part pt, float sc){
        return Math.max(2f, st.half - 0.8f - pt.size * 0.5f * sc);
    }

    /**
     * Деталь завода не выходит за границы своего блока (дуга полёта могла выпучиться наружу). Лимит не меньше
     * самой точки посадки — в конце полёта деталь встаёт ровно на место, без скачка. Работает с tmp.
     */
    static void keepInside(State st, Part pt, float sc, float tx, float ty){
        if(st.kind == ASSEMBLER) return;
        float lim = limOf(st, pt, sc);
        float lx = Math.max(lim, Math.abs(tx - st.cx)), ly = Math.max(lim, Math.abs(ty - st.cy));
        tmp.x = st.cx + Mathf.clamp(tmp.x - st.cx, -lx, lx);
        tmp.y = st.cy + Mathf.clamp(tmp.y - st.cy, -ly, ly);
    }

    static void flying(Part pt, State st, Style sty, int i, float t, float tx, float ty, float stall, float wireA,
                       float tr, float tg, float tb, float time){
        float m = travel(t);
        flightPos(pt, st, i, t);
        float x = tmp.x, y = tmp.y;
        //при нехватке деталь зависает и подрагивает
        if(stall > 0.05f){
            x += Mathf.sin(time * 0.9f + i * 2.1f) * 0.6f * stall;
            y += Mathf.sin(time * 0.7f + i) * 0.9f * stall + 0.8f * stall;
        }
        //печать: в углу деталь «вырастает» из точки, раскалённая; дальше едет ровно, остывает и опускается на место
        float sc = flightScale(t);
        float rot = st.rot;
        float h = 1f - m;
        float hot = Mathf.clamp(1.25f - t * 1.5f);
        float a = Mathf.clamp(t / (prt * 0.8f));
        if(stall > 0.2f) a *= 0.72f + 0.28f * Mathf.sin(time * 0.6f + i * 3f);

        boolean asm = st.kind == ASSEMBLER;
        //у сборщика: расстояние центра детали за гранью своего блока (больше 0 — уже снаружи)
        float sd = 0f, ext = 0f;
        float cX = curX, cY = curY, cFx = curFx, cFy = curFy, cHalf = curHalf;
        if(asm){
            sd = (x - cX) * cFx + (y - cY) * cFy - cHalf;
            ext = pt.size * sc * 0.75f + 2f;
        }
        if(!asm){
            bodyPass(pt, st, sty, x, y, sc, rot, a, m, h, hot, t, tr, tg, tb, zBody, zShadow, zHeat);
        }else if(sd > ext){
            bodyPass(pt, st, sty, x, y, sc, rot, a, m, h, hot, t, tr, tg, tb, zBody, zShadow, zHeat);
        }else if(sd < -ext){
            bodyPass(pt, st, sty, x, y, sc, rot, a, m, h, hot, t, tr, tg, tb, INSIDE_BODY, INSIDE_SHADOW, INSIDE_HEAT);
        }else{
            //деталь проходит грань: внутри — под крышкой блока, снаружи — над зоной; режем по грани, шов ровно по ней
            float face = cX * cFx + cY * cFy + cHalf;
            clipOn = true;
            clipNx = -cFx;
            clipNy = -cFy;
            clipD = -face;
            bodyPass(pt, st, sty, x, y, sc, rot, a, m, h, hot, t, tr, tg, tb, INSIDE_BODY, INSIDE_SHADOW, INSIDE_HEAT);
            clipNx = cFx;
            clipNy = cFy;
            clipD = face;
            bodyPass(pt, st, sty, x, y, sc, rot, a, m, h, hot, t, tr, tg, tb, zBody, zShadow, zHeat);
            clipOn = false;
        }

        float k = Math.min(1f, amount + 0.3f);
        Draw.blend(Blending.additive);
        Draw.z(zGlow);
        //свет раскалённой детали пробивается и сквозь крышку завода: по нему видно путь, даже когда деталь под решёткой
        if(!asm && hot > 0.02f){
            float gs = pt.size * 1.3f + 6f;
            Draw.color(sty.wr, sty.wg, sty.wb, 0.2f * hot * a * k);
            Draw.rect(soft, x, y, gs, gs);
        }
        if(asm){
            //деталь делается в блоке: окно блока светится изнутри, пока деталь растёт
            float pe = prt * 1.5f;
            if(t < pe){
                float kk = 1f - t / pe;
                float pulse = 0.85f + 0.15f * Mathf.sin(time * 0.35f + i * 1.7f);
                float sz = cHalf * 1.45f;
                Draw.color(sty.wr, sty.wg, sty.wb, 0.42f * kk * pulse * k);
                Draw.rect(soft, cX, cY, sz, sz);
                Draw.color(1f, 0.97f, 0.9f, 0.45f * kk * k);
                Draw.rect(soft, cX, cY, sz * 0.4f, sz * 0.4f);
                if(lights) Drawf.light(cX, cY, cHalf * 1.4f, lightC.set(sty.wr, sty.wg, sty.wb, 1f), 0.4f * kk * k);
            }
            //створка: пока деталь идёт через грань, по грани вспыхивает щель
            if(sd < ext && sd > -ext){
                float gate = 1f - Math.abs(sd) / ext;
                gate = gate * gate * (3f - 2f * gate) * a;
                float fxp = cX + cFx * cHalf, fyp = cY + cFy * cHalf;
                boolean faceVert = Math.abs(cFx) > 0.5f;
                float lat = cHalf * 1.5f;
                Draw.color(sty.wr, sty.wg, sty.wb, 0.55f * gate * k);
                Draw.rect(soft, fxp, fyp, faceVert ? 8f : lat, faceVert ? lat : 8f);
                Draw.z(zGlow + Grit.over);
                Draw.color(1f, 0.95f, 0.8f, 0.75f * gate * k);
                Lines.stroke(1.2f);
                float hl = cHalf * 0.55f;
                if(faceVert) Lines.line(fxp, fyp - hl, fxp, fyp + hl);
                else Lines.line(fxp - hl, fyp, fxp + hl, fyp);
                Draw.z(zGlow);
                if(dt > 0f && Mathf.chance(0.5f * dt * amount * gate)){
                    float side = Mathf.range(hl);
                    float sx = faceVert ? fxp : fxp + side, sy = faceVert ? fyp + side : fyp;
                    Grit.spark(sx, sy, Mathf.atan2(cFy, cFx) * Mathf.radDeg + Mathf.range(50f), Mathf.random(0.8f, 2.2f), Mathf.random(10f, 18f), 2.4f, sty.sr, sty.sg, sty.sb);
                }
            }
        }else{
            //сопло в углу: пока деталь печатается, угол горит
            float pe = prt * 1.7f;
            if(t < pe){
                cornerOf(pt, st, i, tx, ty);
                float kk = 1f - t / pe;
                float sz = 10f + pt.size * 0.6f;
                Draw.color(sty.wr, sty.wg, sty.wb, 0.55f * kk * k);
                Draw.rect(soft, corner.x, corner.y, sz, sz);
                Draw.color(1f, 0.95f, 0.8f, 0.6f * kk * k);
                Draw.rect(soft, corner.x, corner.y, sz * 0.45f, sz * 0.45f);
                if(lights) Drawf.light(corner.x, corner.y, 16f, lightC.set(sty.wr, sty.wg, sty.wb, 1f), 0.35f * kk * k);
            }
        }
        //ровный след: ломаная по осям до детали — видна и сквозь крышку завода, где самой детали не видно;
        //у сборщика тянется от грани блока (внутри блока следа нет — там деталь и так видна в окне)
        if(t > prt && (!asm || sd > 0f)){
            float ta = (1f - m * m) * a * k;
            float s0x = pathSx, s0y = pathSy;
            if(asm){
                s0x = cX + cFx * cHalf;
                s0y = cY + cFy * cHalf;
            }
            Draw.z(zGlow + Grit.over);
            for(int pass = 0; pass < 2; pass++){
                if(pass == 0){
                    Draw.color(sty.wr, sty.wg, sty.wb, 0.18f * ta);
                    Lines.stroke(2.4f);
                }else{
                    Draw.color(1f, 0.93f, 0.78f, 0.45f * ta);
                    Lines.stroke(0.7f);
                }
                if(pathLeg2){
                    Lines.line(s0x, s0y, pathMx, pathMy);
                    Lines.line(pathMx, pathMy, x, y);
                }else{
                    Lines.line(s0x, s0y, x, y);
                }
            }
        }
        Draw.blend();
        Draw.reset();

        //искры: при печати — гуще, дальше хвост за деталью
        if(dt > 0f && pt.size > 3f && !(asm && sd < -ext)){
            float rate = t < prt ? 0.55f : 0.22f;
            if(Mathf.chance(rate * dt * amount)){
                Grit.spark(x, y, Mathf.random(360f), Mathf.random(0.2f, 0.8f + (t < prt ? 1.2f : 0f)), Mathf.random(10f, 18f), 2.4f, sty.sr, sty.sg, sty.sb);
            }
        }
    }

    /** Высоты деталей внутри блока (под его крышкой — topRegion лежит на blockOver+0.1). */
    static final float INSIDE_BODY = Layer.blockOver + 0.05f, INSIDE_SHADOW = Layer.blockOver + 0.03f, INSIDE_HEAT = Layer.blockOver + 0.065f;

    /** Резка детали полуплоскостью мира (px*nx + py*ny >= d) — деталь, наполовину вылезшая из блока. */
    static boolean clipOn;
    static float clipNx, clipNy, clipD;

    /** Тень, тело и жар летящей детали на заданных высотах (внутри блока и снаружи высоты разные). */
    static void bodyPass(Part pt, State st, Style sty, float x, float y, float sc, float rot, float a, float m, float h,
                         float hot, float t, float tr, float tg, float tb, float zb, float zs, float zh){
        //тень на блоке: уже и бледнее у самой посадки
        Draw.blend();
        Draw.z(zs);
        silhouette(pt, x - 2.2f * h - 0.4f, y - 3f * h - 0.6f, rot, sc, 0f, 0f, 0f, 0f, 0.28f * a * (1f - m * 0.7f));

        if(st.erekir){
            //голографический призрак: холодное тело + светящийся контур, по мере посадки твердеет
            Draw.z(zb);
            float solid = Mathf.clamp((t - 0.4f) / 0.6f);
            bodyMix(pt, x, y, rot, sc, (0.45f + 0.55f * solid) * a, sty.wr * 0.5f, sty.wg * 0.75f, sty.wb, 0.85f * (1f - solid * 0.55f), tr, tg, tb);
            Draw.blend(Blending.additive);
            Draw.z(zh);
            silhouette(pt, x, y, rot, sc, 0.5f, sty.wr, sty.wg, sty.wb, (0.4f + 0.4f * hot) * a);
            Draw.blend();
        }else{
            Draw.z(zb);
            bodyMix(pt, x, y, rot, sc, a, 1f, 0.55f, 0.2f, 0.12f + 0.6f * hot, tr, tg, tb);
            Draw.blend(Blending.additive);
            Draw.z(zh);
            silhouette(pt, x, y, rot, sc, 0f, sty.wr, sty.wg, sty.wb, (0.2f + 0.3f * hot) * a);
            Draw.blend();
        }
    }

    /** Деталь начинает печататься в своём углу: вспышка, искры, свет. */
    static void printStart(Building b, State st, Style sty, Part pt, int i, float cx, float cy){
        worldPos(pt, cx, cy);
        cornerOf(pt, st, i, tmp.x, tmp.y);
        float x = corner.x, y = corner.y;
        if(st.kind == ASSEMBLER){
            //деталь начинает делаться в блоке: кольцо по окну, вспышка света, искры из окна
            Grit.glow(x, y, 4f, curHalf * 1.1f, 20f, sty.wr, sty.wg, sty.wb, 0.6f);
            Grit.ripple(x, y, 3f, curHalf * 0.95f, 1f, 18f, Grit.zGlow, sty.br, sty.bg, sty.bb, 0.55f);
            for(int k = 0; k < Math.max(3, Math.round(6 * amount)); k++){
                Grit.spark(x, y, Mathf.random(360f), Mathf.random(0.8f, 2.6f), Mathf.random(12f, 24f), 2.8f, sty.sr, sty.sg, sty.sb);
            }
            flashC.set(sty.wr, sty.wg, sty.wb, 1f);
            Lights.addFlash(x, y, curHalf * 1.2f, 0.45f, flashC);
            return;
        }
        Grit.glow(x, y, 3f, 9f + pt.size * 0.3f, 16f, sty.wr, sty.wg, sty.wb, 0.55f);
        for(int k = 0; k < Math.max(2, Math.round(4 * amount)); k++){
            Grit.spark(x, y, Mathf.random(360f), Mathf.random(0.8f, 2.4f), Mathf.random(12f, 22f), 2.6f, sty.sr, sty.sg, sty.sb);
        }
        flashC.set(sty.wr, sty.wg, sty.wb, 1f);
        Lights.addFlash(x, y, 14f, 0.35f, flashC);
    }

    static void landed(Part pt, State st, Style sty, float x, float y, float g, float wireA, float colK, float metK,
                       float tr, float tg, float tb, float stall, int i){
        Draw.blend();
        Draw.z(zBody);
        float jitter = stall > 0.3f ? Mathf.range(0.25f) * stall : 0f;
        x += jitter;
        if(st.kind == ASSEMBLER){
            //три ступени: каркас (тёмно-голубое тело + контур) → цветная краска → металл
            float ma = (0.8f * (1f - colK)) + 0.45f * colK * (1f - metK);
            float mr = Mathf.lerp(0.1f, tr * 0.85f, colK), mg = Mathf.lerp(0.4f, tg * 0.85f, colK), mb = Mathf.lerp(0.55f, tb * 0.85f, colK);
            float a = 0.72f + 0.28f * colK;
            if(g > 0.01f){
                mr = Mathf.lerp(mr, sty.wr, g * 0.7f);
                mg = Mathf.lerp(mg, sty.wg, g * 0.7f);
                mb = Mathf.lerp(mb, sty.wb, g * 0.7f);
                ma = Math.max(ma, g * 0.6f);
            }
            if(wireA > 0.01f){
                Draw.blend(Blending.additive);
                Draw.z(zHeat);
                silhouette(pt, x, y, st.rot, 1f, 0.55f, sty.br, sty.bg, sty.bb, 0.4f * wireA * (0.8f + 0.2f * Mathf.sin(Time.time * 0.2f + i)));
                Draw.blend();
                Draw.z(zBody);
            }
            bodyMix(pt, x, y, st.rot, 1f, a, mr, mg, mb, ma, tr, tg, tb);
        }else if(st.erekir){
            //остывающая кристаллизация: холодный подмес сходит на нет, на шве — оранжевый жар
            bodyMix(pt, x, y, st.rot, 1f, 1f, Mathf.lerp(0.6f, sty.wr, 0.5f), Mathf.lerp(0.9f, sty.wg, 0.5f), 1f, 0.5f * g, tr, tg, tb);
            if(g > 0.01f){
                Draw.blend(Blending.additive);
                Draw.z(zHeat);
                silhouette(pt, x, y, st.rot, 1f, 0f, 1f, 0.6f, 0.28f, 0.4f * g * g);
                silhouette(pt, x, y, st.rot, 1f, 0.35f, sty.wr, sty.wg, sty.wb, 0.5f * g);
                Draw.blend();
            }
        }else{
            bodyMix(pt, x, y, st.rot, 1f, 1f, 1f, 0.6f, 0.22f, 0.45f * g, tr, tg, tb);
            if(g > 0.01f){
                Draw.blend(Blending.additive);
                Draw.z(zHeat);
                silhouette(pt, x, y, st.rot, 1f, 0f, sty.wr, sty.wg, sty.wb, 0.55f * g * g);
                Draw.blend();
            }
        }
    }

    /** Тело детали с подмесом цвета (mix a — доля подмеса) и вставками цвета команды. */
    static void bodyMix(Part pt, float x, float y, float rot, float sc, float a, float mr, float mg, float mb, float ma,
                        float tr, float tg, float tb){
        Shards.Shard s = pt.s;
        s.rot = rot;
        float c = Color.toFloatBits(1f, 1f, 1f, a);
        float mix = ma > 0.004f ? Color.toFloatBits(Math.min(1f, mr), Math.min(1f, mg), Math.min(1f, mb), Math.min(1f, ma)) : Color.clearFloatBits;
        fanC(s, false, x, y, sc, 0f, c, mix);
        if(s.cell){
            float z = Draw.z();
            Draw.z(z + 0.001f);
            float kc = Color.toFloatBits(Math.min(1f, tr * 0.95f), Math.min(1f, tg * 0.95f), Math.min(1f, tb * 0.95f), a);
            fanC(s, true, x, y, sc, 0f, kc, mix);
            Draw.z(z);
        }
    }

    /** Плоская цветная копия детали (grow — на сколько раздвинуть обод). */
    static void silhouette(Part pt, float x, float y, float rot, float sc, float grow, float r, float g, float b, float a){
        if(a <= 0.003f) return;
        Shards.Shard s = pt.s;
        s.rot = rot;
        float c = Color.toFloatBits(1f, 1f, 1f, Math.min(1f, a));
        float m = Color.toFloatBits(Math.min(1f, r), Math.min(1f, g), Math.min(1f, b), 1f);
        fanC(s, false, x, y, sc, grow, c, m);
    }

    /** Веер детали целиком или, если включена резка (clipOn), только часть по одну сторону грани блока. */
    static void fanC(Shards.Shard s, boolean overlay, float x, float y, float sc, float grow, float c, float mix){
        if(clipOn) Shards.fanClip(s, overlay, x, y, sc, grow, c, mix, clipNx, clipNy, clipD);
        else Shards.fan(s, overlay, x, y, sc, grow, c, c, mix, 0f, 0f, 0f);
    }

    /** Аддитивная вспышка детали (в окне свечения). */
    static void glowSil(Part pt, float x, float y, float rot, float sc, float r, float g, float b, float a){
        Draw.blend(Blending.additive);
        Draw.z(zHeat);
        silhouette(pt, x, y, rot, sc, 0f, r, g, b, a);
        Draw.blend();
        Draw.z(zBody);
    }

    // ---------- луч сварки / дуги ----------

    /** Головки на задних углах завода; в зоне сборщика их роль играют модули. */
    static void headPos(Building b, State st, int which){
        float half = st.half * 0.86f;
        float fx = Mathf.cosDeg(st.rot + 90f), fy = Mathf.sinDeg(st.rot + 90f);
        float sx = -fy, sy = fx;
        float side = (which & 1) == 0 ? 1f : -1f;
        tmp.set(b.x - fx * half + sx * half * 0.8f * side, b.y - fy * half + sy * half * 0.8f * side);
    }

    static void weldRig(Building b, State st, Style sty, float stall){
        if(st.kind == ASSEMBLER) return;
        float a = Mathf.clamp(st.tipA) * Math.min(1f, amount + 0.3f);
        if(stall > 0.3f) a *= Mathf.chance(0.5f) ? 0.2f : 0.9f;
        if(a < 0.03f) return;
        headPos(b, st, st.head);
        float hx = tmp.x, hy = tmp.y;
        float x = st.tipX, y = st.tipY;
        float flick = 0.82f + 0.18f * Mathf.sin(Time.time * 1.7f + st.phase);
        if(st.erekir){
            zap(hx, hy, x, y, sty, a * flick, 3.4f, st.phase);
        }else{
            Draw.blend(Blending.additive);
            Draw.z(zGlow + Grit.over);
            Draw.color(sty.br, sty.bg, sty.bb, 0.32f * a * flick);
            Lines.stroke(2.8f);
            Lines.line(hx, hy, x, y);
            Draw.color(1f, 0.97f, 0.88f, 0.9f * a * flick);
            Lines.stroke(0.9f);
            Lines.line(hx, hy, x, y);
            Draw.z(zGlow);
            Draw.color(sty.wr, sty.wg, sty.wb, 0.8f * a);
            Draw.rect(soft, x, y, 11f, 11f);
            Draw.color(1f, 0.9f, 0.7f, 0.6f * a);
            Draw.rect(soft, hx, hy, 6f, 6f);
            Draw.blend();
            Draw.reset();
        }
        if(lights) Drawf.light(x, y, 26f, lightC.set(sty.wr, sty.wg, sty.wb, 1f), 0.55f * a);
        //искры с кончика
        if(dt > 0f && Mathf.chance(0.35f * dt * amount)){
            Grit.spark(x, y, Mathf.random(360f), Mathf.random(1f, 2.6f), Mathf.random(14f, 26f), Mathf.random(3f, 5f), sty.sr, sty.sg, sty.sb);
        }
    }

    /** Ветвистая дуга: ломаная, перерисовывается каждые три кадра. */
    static void zap(float x1, float y1, float x2, float y2, Style sty, float a, float amp, float seed){
        float dx = x2 - x1, dy = y2 - y1;
        float len = Math.max(1f, Mathf.len(dx, dy));
        float nx = -dy / len, ny = dx / len;
        int seg = Mathf.clamp((int)(len / 7f), 3, 9);
        Draw.blend(Blending.additive);
        Draw.z(zGlow + Grit.over);
        for(int pass = 0; pass < 2; pass++){
            if(pass == 0){
                Draw.color(sty.br, sty.bg, sty.bb, 0.45f * a);
                Lines.stroke(2.4f);
            }else{
                Draw.color(1f, 1f, 1f, 0.95f * a);
                Lines.stroke(0.8f);
            }
            arcRand.setSeed((long)(seed * 977f) + (long)(Time.time / 3f) * 7919L + (long)(x2 * 3f));
            float px = x1, py = y1;
            for(int i = 1; i <= seg; i++){
                float t = i / (float)seg;
                float off = i == seg ? 0f : arcRand.range(amp) * Mathf.sin(t * Mathf.pi);
                float qx = x1 + dx * t + nx * off, qy = y1 + dy * t + ny * off;
                Lines.line(px, py, qx, qy);
                px = qx;
                py = qy;
            }
        }
        Draw.z(zGlow);
        Draw.color(sty.wr, sty.wg, sty.wb, 0.75f * a);
        Draw.rect(soft, x2, y2, 12f, 12f);
        Draw.color(sty.sr, sty.sg, sty.sb, 0.45f * a);
        Draw.rect(soft, x2, y2, 6f, 6f);
        Draw.blend();
        Draw.reset();
    }

    // ---------- реконструктор: старый юнит разбирается ----------

    static void drawOld(Building b, State st, Style sty, Cut cut, float p){
        int n = cut.parts.length;
        if(n == 0) return;
        float tr = b.team.color.r, tg = b.team.color.g, tb = b.team.color.b;
        float flight = 0.2f;
        float c0 = st.cx, c1 = st.cy;
        for(int i = 0; i < n; i++){
            Part pt = cut.parts[n - 1 - i];
            //срывается сначала самое дальнее (оружие, броня), корпус — последним
            float to = 0.03f + 0.4f * i / Math.max(1f, n - 1f);
            float t = (p - to) / flight;
            if(t >= 1f) continue;
            worldPos(pt, c0, c1);
            float x = tmp.x, y = tmp.y;
            if(t > 0f){
                float ang = Mathf.angle(pt.lx, pt.ly) + st.rot;
                if(pt.lx * pt.lx + pt.ly * pt.ly < 4f) ang = i * 137.5f;
                float e = t * t;
                //срывается к стенке своего блока и гаснет там — за край не вылетает (там крышка соседа)
                float dist = st.half * 0.8f;
                float ox0 = x, oy0 = y;
                x += Mathf.cosDeg(ang) * dist * e;
                y += Mathf.sinDeg(ang) * dist * e + 5f * Mathf.sin(t * Mathf.pi);
                tmp.set(x, y);
                keepInside(st, pt, 1f, ox0, oy0);
                x = tmp.x;
                y = tmp.y;
                float rot = st.rot + t * (((i & 1) == 0 ? 1f : -1f) * 150f);
                float a = 1f - t * t;
                Draw.blend();
                Draw.z(zShadow);
                silhouette(pt, x - 1f - 3f * t, y - 1.5f - 4f * t, rot, 1f - 0.2f * t, 0f, 0f, 0f, 0f, 0.25f * a);
                Draw.z(zBody + 0.002f);
                bodyMix(pt, x, y, rot, 1f - 0.2f * t, a, sty.wr, sty.wg * 0.8f, sty.wb * 0.6f, 0.55f * t, tr, tg, tb);
                glowSil(pt, x, y, rot, 1f - 0.2f * t, sty.wr, sty.wg, sty.wb, 0.5f * t * a);
                if(dt > 0f && Mathf.chance(0.18f * dt * amount)){
                    Grit.spark(x, y, ang + Mathf.range(40f), Mathf.random(0.5f, 1.6f), Mathf.random(10f, 20f), 3f, sty.sr, sty.sg, sty.sb);
                }
            }else{
                //ещё на месте: накрывает ванильный старый юнит, чтобы не мерцал при срыве соседей
                Draw.blend();
                Draw.z(zBody + 0.002f);
                bodyMix(pt, x, y, st.rot, 1f, 1f - Mathf.clamp(p * 0.8f), 1f, 1f, 1f, 0f, tr, tg, tb);
            }
        }
        Draw.z(zBody);
    }

    // ---------- Эрекир: сетка-скан и уголки ----------

    static void scan(Building b, State st, Style sty, float p, float stall){
        Cut cut = st.cut;
        if(cut == null) return;
        float w = cut.w * 0.5f + 2f, h = cut.h * 0.5f + 2f;
        float a = 0.8f * Math.min(1f, amount + 0.2f) * (stall > 0.3f ? (Mathf.chance(0.4f) ? 0.2f : 0.8f) : 1f);
        Draw.blend(Blending.additive);
        Draw.z(zGlow + Grit.over);
        //линия скана ползёт вдоль юнита по прогрессу
        float sy = -h + 2f * h * Mathf.clamp(p / 0.94f);
        Draw.color(sty.br, sty.bg, sty.bb, 0.8f * a);
        Lines.stroke(1f);
        line(st, -w, sy, w, sy);
        Draw.color(sty.br, sty.bg, sty.bb, 0.18f * a);
        Lines.stroke(3.2f);
        line(st, -w, sy, w, sy);
        //сетка под линией
        Draw.color(sty.br, sty.bg, sty.bb, 0.1f * a);
        Lines.stroke(0.6f);
        int lines = Mathf.clamp((int)(w / 3f), 3, 9);
        for(int i = 0; i <= lines; i++){
            float gx = -w + 2f * w * i / lines;
            line(st, gx, -h, gx, Math.min(sy, h));
        }
        //уголки
        float c = 3.5f + 1.5f * Mathf.sin(Time.time * 0.12f + st.phase);
        Draw.color(sty.br, sty.bg, sty.bb, 0.85f * a);
        Lines.stroke(1f);
        for(int sx = -1; sx <= 1; sx += 2){
            for(int sv = -1; sv <= 1; sv += 2){
                float x = sx * w, y = sv * h;
                line(st, x, y, x - sx * c, y);
                line(st, x, y, x, y - sv * c);
            }
        }
        Draw.blend();
        Draw.reset();
    }

    /** Линия в координатах юнита (повёрнутых вместе с ним). */
    static void line(State st, float x1, float y1, float x2, float y2){
        Lines.line(st.cx + x1 * cosR - y1 * sinR, st.cy + x1 * sinR + y1 * cosR,
            st.cx + x2 * cosR - y2 * sinR, st.cy + x2 * sinR + y2 * cosR);
    }

    // ---------- сборщик: лучи от модулей ----------

    static void assemblerRig(Building b, State st, Style sty, float p, float stall){
        if(st.cut == null) return;
        float a = Math.min(1f, amount + 0.25f);
        int n = Math.max(1, st.moduleN);
        //уголки зоны и линия скана — как у фабрикаторов, но шире
        scan(b, st, sty, p, stall);

        //лучи: чем дальше сборка, тем больше модулей включено
        for(int i = 0; i < st.moduleN; i++){
            float on = Mathf.clamp((p - i * 0.55f / n) / 0.08f);
            if(on <= 0f) continue;
            float mx = st.moduleX[i], my = st.moduleY[i];
            //луч выходит из грани модуля, обращённой в зону (там же вылезают детали)
            float sx = mx + st.srcFx[i + 1] * st.srcHalf[i + 1], sy = my + st.srcFy[i + 1] * st.srcHalf[i + 1];
            //куда бить: по контуру собранной части — точка скользит по деталям
            Cut cut = st.cut;
            int pi = Math.min(cut.parts.length - 1, (int)(((Time.time * 0.02f + i * 0.37f + st.phase) % 1f) * Math.max(1, countLanded(cut, p, st.total))));
            if(pi < 0) pi = 0;
            worldPos(cut.parts[pi], st.cx, st.cy);
            float tx = tmp.x, ty = tmp.y;
            float k = a * on * (stall > 0.3f ? (Mathf.chance(0.45f) ? 0.15f : 0.7f) : 1f);
            zap(sx, sy, tx, ty, sty, k * 0.7f, 2.8f, st.phase + i * 31f);
            //«пакеты энергии» бегут по лучу к юниту
            float u = (Time.time * 0.017f + i * 0.3f) % 1f;
            Draw.blend(Blending.additive);
            Draw.z(zGlow);
            Draw.color(1f, 1f, 1f, 0.7f * k);
            Draw.rect(soft, Mathf.lerp(sx, tx, u), Mathf.lerp(sy, ty, u), 5f, 5f);
            Draw.blend();
        }
        if(lights) Drawf.light(st.cx, st.cy, 70f, lightC.set(sty.wr, sty.wg, sty.wb, 1f), 0.4f * Mathf.clamp(p * 1.6f) * a);
        //кончик последней посадки — оранжевые искры, как у остальных
        if(st.tipA > 0.02f) st.tipA = Math.max(0f, st.tipA - dt / 28f);
        if(dt > 0f && Mathf.chance(0.18f * dt * amount) && st.moduleN > 0){
            Grit.spark(st.tipX, st.tipY, Mathf.random(360f), Mathf.random(1f, 2.5f), Mathf.random(14f, 24f), 4f, sty.sr, sty.sg, sty.sb);
        }
    }

    static int countLanded(Cut cut, float p, float total){
        int n = cut.parts.length;
        float flight = Mathf.clamp(FLIGHT_TICKS / total, 1f / Math.max(1, n), 0.28f);
        int c = 0;
        for(int i = 0; i < n; i++) if(p >= landAt(i, n, flight)) c++;
        return Math.max(1, c);
    }

    static void stageBurst(Building b, State st, Style sty, int stage, float cx, float cy){
        float r = st.cut == null ? 20f : Math.max(st.cut.w, st.cut.h) * 0.6f;
        Grit.ripple(cx, cy, r * 0.3f, r * 1.6f, 1.2f, 24f, Grit.zGlow, sty.br, sty.bg, sty.bb, 0.8f);
        Grit.glow(cx, cy, r * 0.5f, r * 1.8f, 20f, sty.wr, sty.wg, sty.wb, 0.5f);
        for(int i = 0; i < Math.round(10 * amount); i++){
            float ang = Mathf.random(360f);
            Grit.spark(cx + Mathf.cosDeg(ang) * r * 0.5f, cy + Mathf.sinDeg(ang) * r * 0.5f, ang, Mathf.random(1.5f, 3.5f), Mathf.random(16f, 30f), 4f, sty.sr, sty.sg, sty.sb);
        }
        flashC.set(sty.br, sty.bg, sty.bb, 1f);
        Lights.addFlash(cx, cy, 50f + r, 0.8f, flashC);
        Effect.shake(st.heavy ? 1.6f : 0.9f, 12f, cx, cy);
    }

    // ---------- выпуск ----------

    static void release(Building b, State st, Style sty){
        float cx = st.cx, cy = st.cy;
        st.relT = 1f;
        float r = st.cut == null ? 14f : Math.max(st.cut.w, st.cut.h) * 0.6f;
        float rotRad = (st.rot + 90f);
        boolean assembler = st.kind == ASSEMBLER;
        //вспышка света и кольцо по полу
        flashC.set(sty.wr, sty.wg, sty.wb, 1f);
        Lights.addFlash(cx, cy, assembler ? 90f : 56f, 0.9f, flashC);
        Grit.glow(cx, cy, r * 0.6f, r * 2.4f, 22f, sty.br, sty.bg, sty.bb, 0.55f);
        float[] tc = st.kind == RECON ? tierColors[Mathf.clamp(st.tier, 0, 3)] : new float[]{sty.br, sty.bg, sty.bb};
        Grit.ripple(cx, cy, r * 0.5f, r * (assembler ? 2.8f : 2.2f), 1.8f, 30f, Grit.zGlow, tc[0], tc[1], tc[2], 0.9f);
        Grit.ripple(cx, cy, r * 0.3f, r * (assembler ? 2f : 1.5f), 1f, 22f, Grit.zGlow, 1f, 1f, 1f, 0.5f);
        //пыль/пар: из выходного люка у заводов, по кругу у сборщика
        int puffs = Math.round((assembler ? 14 : 6) * Math.min(1.5f, amount));
        for(int i = 0; i < puffs; i++){
            float ang = assembler ? i * 360f / puffs : rotRad + Mathf.range(55f);
            float ox = assembler ? cx : cx + Mathf.cosDeg(rotRad) * st.half * 0.9f;
            float oy = assembler ? cy : cy + Mathf.sinDeg(rotRad) * st.half * 0.9f;
            if(st.erekir){
                Grit.smoke(ox, oy, 3f, 9f, 0.25f, 46f, 0.92f, 0.28f);
                Grit.dust(ox, oy, ang, Mathf.random(0.8f, 2f), 2.5f, 7f, 30f, 0.62f, 0.85f, 0.95f, 0.3f);
            }else{
                Grit.smoke(ox, oy, 3f, 9f, 0.3f, 50f, 0.88f, 0.3f);
                Grit.dust(ox, oy, ang, Mathf.random(0.8f, 2.2f), 2.5f, 7f, 30f, 0.72f, 0.68f, 0.6f, 0.34f);
            }
        }
        for(int i = 0; i < Math.round(12 * amount); i++){
            Grit.spark(cx, cy, Mathf.random(360f), Mathf.random(1.5f, 4f), Mathf.random(16f, 34f), 4.5f, sty.sr, sty.sg, sty.sb);
        }
        if(st.kind == RECON) st.exhaustT = 0f;
        else st.exhaustT = assembler ? 0f : 30f;
        if(assembler){
            //финал сборщика: T5 мощнее — несколько ударных волн, кольцо пыли, встряска
            Effect.shake(st.heavy ? 3.2f : 1.4f, st.heavy ? 30f : 16f, cx, cy);
            if(st.heavy){
                Grit.ripple(cx, cy, 4f, 120f, 2.2f, 56f, Grit.zGlow, sty.br, sty.bg, sty.bb, 0.8f);
                Grit.ripple(cx, cy, 4f, 86f, 1.4f, 42f, Grit.zGlow, 1f, 1f, 1f, 0.6f);
                Grit.glow(cx, cy, 14f, 90f, 32f, sty.br, sty.bg, sty.bb, 0.42f);
                flashC.set(1f, 1f, 1f, 1f);
                Lights.addFlash(cx, cy, 150f, 1.3f, flashC);
                for(int i = 0; i < 24; i++){
                    float ang = i * 15f;
                    Grit.dust(cx + Mathf.cosDeg(ang) * 14f, cy + Mathf.sinDeg(ang) * 14f, ang, Mathf.random(2f, 3.4f), 4f, 10f, 40f, 0.55f, 0.75f, 0.9f, 0.3f);
                }
            }
        }
    }

    /** Хвост после выпуска: вспышка контура юнита и дымок из люка (рисуется, пока постройка уже не «в работе»). */
    static void tail(Building b, State st, Style sty){
        if(st.relT > 0f){
            Cut cut = st.cut;
            float k = st.relT;
            st.relT = Math.max(0f, st.relT - dt / 16f);
            if(cut != null && cut.parts.length > 0){
                cosR = Mathf.cosDeg(st.rot);
                sinR = Mathf.sinDeg(st.rot);
                //полная аддитивная вспышка собранного юнита: прячет стык с настоящим юнитом, который становится видимым
                float fa = k * k;
                for(Part pt : cut.parts){
                    worldPos(pt, st.cx, st.cy);
                    glowSil(pt, tmp.x, tmp.y, st.rot, 1f, 1f, 0.97f, 0.9f, 0.8f * fa);
                }
            }
        }
        if(st.exhaustT > 0f){
            st.exhaustT -= dt;
            st.sparkT -= dt;
            if(st.sparkT <= 0f){
                st.sparkT = 5f / Math.max(0.3f, amount);
                float ang = st.rot + 90f;
                float ox = st.cx + Mathf.cosDeg(ang) * st.half * 0.95f, oy = st.cy + Mathf.sinDeg(ang) * st.half * 0.95f;
                Grit.smoke(ox + Mathf.range(3f), oy + Mathf.range(3f), 2.5f, 8f, 0.28f, 44f, st.erekir ? 0.95f : 0.85f, 0.22f);
            }
        }
    }
}
