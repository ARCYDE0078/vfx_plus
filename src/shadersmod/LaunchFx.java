package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.math.Interp;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.math.geom.Vec3;
import arc.struct.FloatSeq;
import arc.struct.IntFloatMap;
import arc.struct.IntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Interval;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.gen.Drawc;
import mindustry.gen.Groups;
import mindustry.gen.LaunchPayload;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.game.SectorInfo;
import mindustry.type.Item;
import mindustry.type.Sector;
import mindustry.world.Block;
import mindustry.world.blocks.campaign.LandingPad;
import mindustry.world.blocks.campaign.LaunchPad;
import mindustry.world.blocks.environment.Floor;

/**
 * Пусковые и посадочные площадки: капсула летит «в 3D» и гораздо дальше ванильной.
 *
 * Ваниль: LaunchPayload живёт 120 тиков, капсула растёт в 2.3 раза и уезжает на ~100 единиц вверх по экрану, гаснет;
 * посадка — то же наоборот за 150 тиков. Здесь капсула — плоский спрайт, как в ванили (по просьбе игрока), но на настоящей
 * высоте через Sky (перспектива от камеры): при движении камеры смещается быстрее земли (паралакс), растёт к камере.
 * Взлёт: нехотя отрывается, медленный разгон, завал на курс — и низко над землёй за край экрана (~5 с), а не таяние
 * над площадкой.
 * Посадка: заходит по той же линии с края кадра, тормозит с самого входа и мягко опускается до касания ровно
 * в ванильный момент (звук удара и выдача ресурсов привязаны к arrivalDuration — 2.5 с, растянуть нельзя, не трогая игру).
 * Чтобы она летела так же долго, как взлёт (по просьбе игрока), капсула вылетает ЗАРАНЕЕ: момент посадки предсказуем
 * по таймерам площадки (остывание, вода, разгрузка, в кампании — таймер импорта), подлёт landPre тиков идёт до начала
 * ванильного прилёта и переходит в него без шва (см. eta / steer). Прогноз может и не сбыться (вода или разгрузка
 * замерли), поэтому капсула на подлёте не останавливается никогда: чуть сбавляет ход, а не хватает — падает рядом
 * с площадкой и сгорает (Wrecks).
 * Курс у всех ОДИН (по просьбе игрока): улетают и прилетают с одной стороны;
 * путь пологий, чтобы перспектива не разводила капсулы веером (см. gamma). В кампании курс — к сектору назначения,
 * как он лежит на глобусе относительно текущего; посадочные заходят со стороны сектора, шлющего их ресурс (bearing).
 * Набор высоты по дальности цели (profile): сосед — сразу ложится на курс, далёкий сектор — долгий плавный разворот,
 * вне кампании — средний.
 * Огни — ванильная звезда (Fill.light + 4 луча цвета Pal.engine, крутится вместе с капсулой), только в перспективе;
 * под ней факел к «своей земле». Шлейф — трёхмерный дым Sky; у земли облако выхлопа расползается от площадки.
 * Тень бежит по земле по солнцу и размывается с высотой.
 *
 * Как прячем ванильную капсулу взлёта, не ломая доставку: LaunchPayload при remove() (в конце жизни) отправляет ресурсы
 * в сектор назначения. Поэтому сущность НЕ трогаем в Groups.all (обновление и remove() идут как в ванили), а только
 * вынимаем из Groups.draw (её draw() больше не зовётся) и глушим её интервал дыма (Fx.rocketSmoke шёл бы по старой
 * траектории). Сгенерированный remove() потом зовёт Groups.draw.removeIndex(this, −1) — это поиск по массиву и
 * пустой выход, если её там нет; поэтому индекс ставим −1.
 * Капсула, стоящая на пусковой площадке (ваниль рисует её всегда, даже сразу после пуска — была бы «вторая»), тоже наша:
 * у блоков LaunchPad podRegion подменён пустым регионом, капсулу на площадку рисуем сами.
 *
 * Посадка: прилёт рисует сам LandingPadBuild.draw, пока arriving != null. Логику не трогаем: только на время отрисовки
 * блоков (Trigger.drawOver → postDraw, тот же кадр, обновлений между ними нет) arriving = null и cooldown = 0 —
 * ваниль ничего не рисует, затем возвращаем. Страховка — возврат и в Trigger.update. После касания (cooldown, капсула
 * «разгружается» на площадке) — снова ваниль.
 * Настройка 0 / мод выключен — регионы возвращаются, всё как в ванили.
 */
final class LaunchFx{
    static final float zPod = Layer.weather - 1f;
    static final float zFlame = Layer.weather - 1.05f;
    /** Слой ванильных огней: ниже капсулы, внутри захвата свечения (bloom). */
    static final float zStar = Layer.effect + 0.001f;
    static final float zShadow = Layer.darkness;
    /** Ночью (освещение карты) капсула, огни и факел — над темнотой (Layer.light = 140), но до конца захвата PostFx (+5)
     *  и после прохода отражённого света (+1). Раньше их ночью «проявлял» большой Drawf.light вокруг капсулы — он же
     *  освещал землю под летящей капсулой (отзыв: «в темноте они не должны освещать то, что на земле»). */
    static final float zStarNight = Layer.light + 1.9f, zFlameNight = Layer.light + 1.95f, zPodNight = Layer.light + 2f;
    static final float zPadPod = Layer.block + 0.02f;

    /** Солнце: тени уходят вниз-влево, как у авиации (shadowTX/TY = −12/−13). */
    static final float sunX = -0.68f, sunY = -0.73f;
    /**
     * Курс вне кампании (и когда цели нет): «на север» чуть вправо — как ванильная траектория (12 вправо на 100 вверх).
     * В кампании капсулы летят к сектору назначения, посадочные заходят со стороны сектора-отправителя — см. aim / landHeading.
     */
    static final float heading = 83f;
    static final Vec3 tmpV = new Vec3();
    /** Пустая площадка после пуска, затем новая капсула проявляется (тики). */
    static final float padHide = 100f, padFade = 45f;

    /**
     * Пути взлёта и посадки (посадка идёт по своему пути задом наперёд): по длине пути l от площадки — d вдоль курса
     * и высота h. Единицы опорные: высота «камеры» Sky.camH = refCam; в мир — ×camH/refCam, так что на любом экране
     * (на телефоне в кадре в разы меньше мира) полёт выглядит одинаково, а зум картинку просто масштабирует (camH от зума
     * не зависит — см. Sky).
     * Пути пологие нарочно: высота держится около трети-половины камеры. Перспектива разносит высокое от центра экрана —
     * капсулы слева и справа разлетались бы веером; на такой высоте экранное направление задаёт курс (на краю кадра
     * отклонение ~10°), а паралакс при движении камеры остаётся. Наклоны путей — gamma: профиль взлёта зависит от дальности цели (profile).
     */
    static final float refCam = 337f, pathStep = 4f, gEnd = 3f;
    static final int pathN = 400;
    /**
     * Профили взлёта: 0 — быстрый разворот (сектор назначения рядом; им же, задом наперёд, идёт посадка),
     * profN — самый плавный (сектор далеко), между ними — смесь. Таблицы d/h по длине пути, считаются по требованию.
     */
    static final int profN = 8;
    static final float[][] profD = new float[profN + 1][], profH = new float[profN + 1][];
    /** Плавный (дальний) профиль: длина разворота на курс и наклон к его концу. */
    static final float farTurn = 380f, farG = 6f;
    /** Дальность цели в шагах между соседними секторами: до nearHops — разворот сразу, от farHops — самый плавный. */
    static final float nearHops = 1f, farHops = 6f;
    /** Профиль, когда цели нет (песочница, пуск «в никуда»): посередине. */
    static final int profDefault = profN / 2;
    /**
     * Посадка: длина пути и профиль скорости v(τ) = vf + (v0 − vf)·(1 − τ)^p по доле прилёта τ. Ванильный прилёт — ровно
     * arrivalDuration (2.5 с: под него удар в звуке и выдача ресурсов), поэтому замедлить можно только путём: короткий заход
     * (у края кадра или сразу на виду, с проявлением), торможение с самого входа и мягкий спуск, к касанию скорость сходит
     * на vf без рывка (замедление тоже к нулю). Раньше путь был 320 — первую секунду капсула летела за кадром и проносилась.
     */
    static final float landLen = 110f, landVf = 0.15f, landP = 1.5f;
    /**
     * Посадка с подлётом: капсула появляется за landPre тиков до ванильного прилёта и всего летит landPre + arrivalDuration
     * (~5 с, как взлёт до края кадра) по пути landLenLong — с края кадра, как взлёт туда уходит. Профиль скорости тот же,
     * разгон наоборот: торможение с входа, к касанию мягко. Если момент посадки предсказать не вышло — короткий путь, как раньше.
     */
    static final float landPre = 150f, landLenLong = 300f;
    /** Подлёт не останавливается (см. steer): темп не ниже landPace, за стык с ванильным прилётом — не дальше landOver тиков.
     *  Если до посадки меньше landMin тиков, заранее не вылетаем. */
    static final float landPace = 0.6f, landOver = 30f, landMin = 30f;
    /** Замеры притока воды и разгрузки (Meter): длина окна в тиках и сколько последних окон помнить. */
    static final float meterWindow = 45f;
    static final int meterKeep = 4;
    /** Прогноз «никогда» (нет воды, некуда выгружать, нечего импортировать…). */
    static final float never = Float.POSITIVE_INFINITY;
    /** Взлёт: ускорение по пути (на тик²), доля тяги на отрыве и время её набора — капсула уходит за кадр за ~5 с. */
    static final float liftAcc = 0.0065f, liftBase = 0.3f, liftRamp = 50f;

    static float[] profD(int i){
        if(profD[i] == null){
            float f = i / (float)profN;
            float[] d = new float[pathN + 1], h = new float[pathN + 1];
            for(int j = 1; j <= pathN; j++){
                float g = gamma((j - 0.5f) * pathStep, f);
                d[j] = d[j - 1] + Mathf.cosDeg(g) * pathStep;
                h[j] = h[j - 1] + Mathf.sinDeg(g) * pathStep;
            }
            profH[i] = h;
            profD[i] = d;
        }
        return profD[i];
    }

    /** Наклон пути к горизонту на длине l для профиля f (0 — быстрый разворот, 1 — плавный). */
    static float gamma(float l, float f){
        return f <= 0f ? quickGamma(l) : f >= 1f ? farGamma(l) : Mathf.lerp(quickGamma(l), farGamma(l), f);
    }

    /**
     * Плавный набор высоты (сектор далеко) — как гравитационный разворот ракеты: отрыв вертикальный, завал на курс
     * начинается исподволь сразу и растянут на весь видимый полёт (~5.5 с), равномерно по времени (капсула разгоняется,
     * поэтому по пути — по корню: внизу медленно идёт, поворачивает побольше, наверху быстро — поменьше). Наклон и скорость
     * его изменения непрерывны. Самый быстрый поворот ~28°/с против 73°/с у быстрого профиля, радиус дуги втрое больше;
     * выше он забирается (к уходу за кадр ~0.47 высоты камеры против 0.31) — за край кадра уходит за то же время.
     */
    static float farGamma(float l){
        if(l < farTurn) return Mathf.lerp(90f, farG, Interp.smoother.apply((float)Math.sqrt(Mathf.clamp(l / farTurn))));
        return Mathf.lerp(farG, gEnd, Interp.smooth.apply(Mathf.clamp((l - farTurn) / 250f)));
    }

    /**
     * Быстрый разворот (сектор рядом — «сразу на курс»; и путь посадки): вертикальный отрыв до 12, завал до 14° к 90,
     * дальше почти горизонтально.
     */
    static float quickGamma(float l){
        if(l < 90f) return Mathf.lerp(90f, 14f, Interp.smooth.apply(Mathf.clamp((l - 12f) / 78f)));
        return Mathf.lerp(14f, gEnd, Interp.smooth.apply(Mathf.clamp((l - 90f) / 250f)));
    }

    /** Капсула в точке пути l (опорные единицы) над своей площадкой: мировые gx, gy, h и наклон. */
    static void at(Pod p, float l){
        //масштаб — раз на капсулу: camH меняется только с размером окна (поворот телефона) — капсула не переезжает
        if(p.sc <= 0f) p.sc = Sky.camH / refCam;
        float sc = p.sc;
        float[] pd = profD(p.prof), ph = profH[p.prof];
        float d, h;
        float end = pathN * pathStep;
        if(l >= end){
            d = pd[pathN] + (l - end) * Mathf.cosDeg(gEnd);
            h = ph[pathN] + (l - end) * Mathf.sinDeg(gEnd);
        }else{
            float f = l / pathStep;
            int i = (int)f;
            float a = f - i;
            d = Mathf.lerp(pd[i], pd[i + 1], a);
            h = Mathf.lerp(ph[i], ph[i + 1], a);
        }
        p.l = l;
        p.gx = p.x0 + p.hx * d * sc;
        p.gy = p.y0 + p.hy * d * sc;
        p.h = h * sc;
        p.gamma = gamma(l, p.prof / (float)profN);
        p.v = p.vr * sc;
    }

    static final class Pod{
        boolean landing;
        float x0, y0;
        /** Курс: единичный вектор вдоль пути на земле. */
        float hx = Mathf.cosDeg(heading), hy = Mathf.sinDeg(heading);
        float gx, gy, h;
        /** l — пройденный путь и vr — скорость в опорных единицах; v — та же скорость в мире, sc — масштаб опорных в мир. */
        float l, vr, v, sc, gamma;
        float t, rot, spin;
        float trailAcc;
        float w, hh;
        TextureRegion region;
        float padSize;
        Floor floor;
        /** Цвет пыли пола под площадкой — им подкрашены клубы выхлопа у земли. */
        final Color dust = new Color();
        boolean done;
        //посадка: fin — доля пути, dur — всё время посадки (с подлётом), arr — ванильный прилёт, len — длина пути
        float fin, dur, arr, len, rotAmp;
        /** До касания (тики); подлёт: темп времени капсулы s, «потеряна» lost, возраст age. */
        float rem, s = 1f, lost, age;
        /** Стык с ванильным прилётом (см. land): разница во времени lag, её наклон slope и остаток прилёта span на стыке. */
        float lag, slope, span;
        /** Пошёл ванильный прилёт; подлёт сорван (прогноз не сбылся) — капсула уходит в крушение. */
        boolean vanilla, abort;
        int seen;
        /** Профиль пути (см. profN): у посадки всегда 0. */
        int prof;
        /** Где капсула была на экране в прошлом кадре (для маски отражений: блики в воде — свечение прошлого кадра). */
        float mx = Float.NaN, my;
    }

    static final Seq<Pod> pods = new Seq<>(false, 8, Pod.class);
    static final IntMap<Pod> landers = new IntMap<>();
    /** Посадочные площадки в зоне: замеры притока воды и разгрузки — для прогноза посадки. */
    static final IntMap<PadRec> recs = new IntMap<>();
    static Seq<LandingPad> padBlocks;

    static final class PadRec{
        Building build;
        final Meter water = new Meter(), unload = new Meter();
        /** Вода и предметы в прошлом кадре. */
        float liquid;
        int items;
        /** Посадка уже предрешена (ждать только таймеров) — см. eta. */
        boolean sure;
        /** Подлёт по замерам сорвался: до следующей посадки капсулу заранее выпускаем только по верному прогнозу. */
        boolean burned;
        int seen;
    }

    /**
     * Темп притока воды или разгрузки: среднее по окнам в meterWindow тиков, в прогноз идёт самое МЕДЛЕННОЕ из последних.
     * Предметы уходят по одному, вода и разгрузка часто идут рывками: по мгновенному темпу площадка «разгружалась» втрое
     * быстрее, чем на деле, капсула вылетала рано и стояла в воздухе. Занизить темп безвредно — капсула просто появится
     * позже и ближе.
     */
    static final class Meter{
        final float[] rates = new float[meterKeep];
        int count, head;
        float sum, time;

        void add(float amount, float ticks){
            sum += amount;
            time += ticks;
            if(time < meterWindow) return;
            rates[head] = sum / time;
            head = (head + 1) % meterKeep;
            count = Math.min(count + 1, meterKeep);
            cut();
        }

        /** Окно прервано (вода под пробку, площадка опустела) — неполное не в счёт. */
        void cut(){
            sum = time = 0f;
        }

        /** Осторожный темп, в тик; 0 — замеров ещё мало или сейчас не идёт. */
        float slow(){
            if(count < 2) return 0f;
            float r = rates[0];
            for(int i = 1; i < count; i++) r = Math.min(r, rates[i]);
            return r;
        }

        /** Самый быстрый из последних — для чужой площадки в очереди: успеет ли она раньше. */
        float fast(){
            float r = 0f;
            for(int i = 0; i < count; i++) r = Math.max(r, rates[i]);
            return r;
        }
    }
    static final ObjectMap<LaunchPad, TextureRegion> saved = new ObjectMap<>();
    static final IntFloatMap launched = new IntFloatMap();
    static final Seq<LaunchPayload> found = new Seq<>(false, 4, LaunchPayload.class);
    /** Посадочные площадки с прилётом в этом кадре — их ванильную отрисовку прилёта прячем. */
    static final Seq<LandingPad.LandingPadBuild> arriving = new Seq<>(false, 4, LandingPad.LandingPadBuild.class);
    static final Seq<LandingPad.LandingPadBuild> stashB = new Seq<>(false, 4, LandingPad.LandingPadBuild.class);
    static final Seq<Item> stashI = new Seq<>(false, 4, Item.class);
    static final FloatSeq stashC = new FloatSeq(4);
    static final Rand rand = new Rand();
    static final Rect view = new Rect(), landView = new Rect();
    static final Color tmp = new Color(), tmp2 = new Color();
    static final Cons<Building> padVisit = LaunchFx::visitPad;
    /** Вместо Interval у сущности: get() всегда «рано» → её Fx.rocketSmoke не идёт. */
    static final Interval mute = new Interval(){
        @Override
        public boolean get(float time){
            return false;
        }

        @Override
        public boolean get(int id, float time){
            return false;
        }
    };

    static TextureRegion empty;
    static boolean swapped;
    static float amount, clock, dt;
    static int frame;

    private LaunchFx(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] launch fx", t);
                pods.clear();
                landers.clear();
                Wrecks.clear();
                arriving.clear();
                restore();
            }
        });
        Events.run(Trigger.drawOver, LaunchFx::hideArrivals);
        Events.run(Trigger.postDraw, LaunchFx::showArrivals);
        //страховка: если кадр оборвался между drawOver и postDraw, прилёт вернётся до обновления площадки
        Events.run(Trigger.update, LaunchFx::showArrivals);
    }

    static void clear(){
        showArrivals();
        pods.clear();
        landers.clear();
        Wrecks.clear();
        recs.clear();
        arriving.clear();
        launched.clear();
    }

    // ---------- подмена капсулы на пусковой площадке ----------

    static void swap(){
        if(swapped) return;
        if(empty == null){
            //регион нулевого размера: Draw.rect рисует вырожденный квад, т. е. ничего
            empty = new TextureRegion(Core.atlas.white());
            empty.width = 0;
            empty.height = 0;
        }
        for(Block b : Vars.content.blocks()){
            if(b instanceof LaunchPad lp && lp.podRegion != null && lp.podRegion != empty){
                saved.put(lp, lp.podRegion);
                lp.podRegion = empty;
            }
        }
        swapped = true;
    }

    static void restore(){
        if(!swapped) return;
        for(ObjectMap.Entry<LaunchPad, TextureRegion> e : saved){
            if(e.key.podRegion == empty) e.key.podRegion = e.value;
        }
        saved.clear();
        swapped = false;
    }

    static TextureRegion podOf(Block block){
        TextureRegion r = block instanceof LaunchPad lp ? saved.get(lp) : null;
        return r != null ? r : Core.atlas.find("launchpod");
    }

    // ---------- прятки ванильного прилёта ----------

    static void hideArrivals(){
        for(int i = 0; i < arriving.size; i++){
            LandingPad.LandingPadBuild b = arriving.items[i];
            if(b.arriving == null) continue;
            stashB.add(b);
            stashI.add(b.arriving);
            stashC.add(b.cooldown);
            b.arriving = null;
            b.cooldown = 0f;
        }
        arriving.clear();
    }

    static void showArrivals(){
        if(stashB.size == 0) return;
        for(int i = 0; i < stashB.size; i++){
            LandingPad.LandingPadBuild b = stashB.items[i];
            if(b.arriving == null){
                b.arriving = stashI.items[i];
                b.cooldown = stashC.items[i];
            }
        }
        stashB.clear();
        stashI.clear();
        stashC.clear();
    }

    // ---------- кадр ----------

    static void draw(){
        arriving.clear();
        amount = Puffs.amount(FxSettings.launch);
        if(amount <= 0f || Vars.state.isMenu()){
            //выключили — ваниль целиком (капсулы, уже снятые с отрисовки, долетят невидимыми: их ресурсы всё равно дойдут)
            restore();
            pods.clear();
            landers.clear();
            Wrecks.clear();
            return;
        }
        swap();
        Draw.reset();
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        clock += dt;
        frame++;
        catchPayloads();

        Sky.frame();
        Core.camera.bounds(view);
        float z = Draw.z();

        for(int i = pods.size - 1; i >= 0; i--){
            Pod p = pods.items[i];
            if(dt > 0f) fly(p, dt);
            if(p.done){
                pods.remove(i);
                continue;
            }
            drawPod(p);
        }

        //площадки: пусковые — в кадре, посадочные — с большим запасом (капсула заходит издалека, её видно раньше площадки)
        landView.set(view).grow(profD(0)[(int)(landLenLong / pathStep)] * Sky.camH / refCam * 1.6f + 64f);
        view.grow(64f);
        for(TeamData data : Vars.state.teams.present){
            if(data.buildingTree != null) data.buildingTree.intersect(landView, padVisit);
        }
        //брошенные капсулы: живут сами по себе, уже без площадки
        Wrecks.draw(dt, amount);
        //площадка ушла из кадра или снесена — её капсулу забываем
        IntMap.Entries<Pod> en = landers.entries();
        while(en.hasNext()){
            if(en.next().value.seen != frame) en.remove();
        }
        IntMap.Entries<PadRec> er = recs.entries();
        while(er.hasNext()){
            if(er.next().value.seen != frame) er.remove();
        }

        Draw.reset();
        Draw.z(z);
    }

    static void visitPad(Building b){
        if(b instanceof LandingPad.LandingPadBuild lb){
            land(lb);
        }else if(b instanceof LaunchPad.LaunchPadBuild && view.contains(b.x, b.y)){
            drawPad(b);
        }
    }

    /** Новые LaunchPayload: снять с отрисовки, заглушить их дым, завести свою капсулу. До Groups.draw.draw — тот же кадр. */
    static void catchPayloads(){
        var group = Groups.draw;
        found.clear();
        for(int i = 0, n = group.size(); i < n; i++){
            Drawc d = group.index(i);
            if(d instanceof LaunchPayload lp) found.add(lp);
        }
        for(int i = 0; i < found.size; i++){
            LaunchPayload lp = found.items[i];
            group.remove(lp);
            lp.setIndex__draw(-1);
            lp.in(mute);
            start(lp);
        }
        found.clear();
    }

    static void start(LaunchPayload lp){
        Building pad = Vars.world.buildWorld(lp.x, lp.y);
        Block block = pad != null ? pad.block : null;
        Pod p = new Pod();
        p.x0 = p.gx = lp.x;
        p.y0 = p.gy = lp.y;
        aim(p);
        at(p, 0f);
        //как ваниль: стартует ровно как стояла на площадке и закручивается на 130 ± 50° за первые 2 с
        p.rot = 0f;
        p.spin = (130f + Mathf.randomSeedRange(lp.id + 7L, 50f)) / 120f;
        setup(p, podOf(block), block != null ? block.size * Vars.tilesize : 24f);
        pods.add(p);
        if(pad != null) launched.put(pad.pos(), clock);
        groundBurst(p);
    }

    static void setup(Pod p, TextureRegion region, float padSize){
        p.region = region;
        p.w = region.width * region.scl();
        p.hh = region.height * region.scl();
        p.padSize = padSize;
        p.floor = Vars.world.floorWorld(p.x0, p.y0);
        if(p.floor != null && !p.floor.isLiquid) Puffs.floorColor(p.floor, p.dust);
        else p.dust.set(0.7f, 0.7f, 0.72f, 1f);
    }

    /** Отрыв или касание: пыль цвета пола кольцом и низкое облако выхлопа. */
    static void groundBurst(Pod p){
        float half = p.padSize / 2f;
        int n = Math.max(4, (int)(16 * Math.min(amount, 1.5f)));
        for(int i = 0; i < n; i++){
            float ang = i * 360f / n + rand.range(10f);
            Puffs.dust(p.x0 + Mathf.cosDeg(ang) * half, p.y0 + Mathf.sinDeg(ang) * half, ang, 3, p.dust, 0.75f);
        }
        for(int i = 0; i < n * 3 / 2; i++) groundBillow(p, 1.25f);
    }

    /** Клуб выхлопа у земли: катится от площадки во все стороны. */
    static void groundBillow(Pod p, float force){
        float ang = rand.random(360f);
        float r = p.padSize * rand.random(0.15f, 0.45f);
        float grey = rand.random(0.7f, 0.82f);
        Sky.P s = Sky.smoke(p.x0 + Mathf.cosDeg(ang) * r, p.y0 + Mathf.sinDeg(ang) * r, rand.random(1f, 3f), rand.random(180f, 300f),
            3.5f, rand.random(11f, 19f) * (0.8f + p.padSize / 60f), grey, rand.random(0.45f, 0.6f));
        //оттенок пола (пыль, поднятая выхлопом)
        s.r = Mathf.lerp(s.r, p.dust.r, 0.2f);
        s.g = Mathf.lerp(s.g, p.dust.g, 0.2f);
        s.b = Mathf.lerp(s.b, p.dust.b, 0.2f);
        float spd = rand.random(0.55f, 1.35f) * force;
        s.vx = Mathf.cosDeg(ang) * spd;
        s.vy = Mathf.sinDeg(ang) * spd;
        s.drag = 0.028f;
        s.vh = rand.random(0.02f, 0.09f);
        s.dragH = 0.004f;
    }

    // ---------- взлёт ----------

    static void fly(Pod p, float dt){
        float ph = Mathf.clamp(p.t / liftRamp);
        //первые ~0.8 с тяга набирается: капсула нехотя отрывается, потом уходит всё быстрее
        p.vr += liftAcc * (liftBase + (1f - liftBase) * ph) * dt;
        float ox = p.gx, oy = p.gy, oh = p.h;
        at(p, p.l + p.vr * dt);
        //как ваниль — закрутка в первые 2 с, дальше медленнее
        p.rot += p.spin * dt * (p.t < 120f ? 1f : 0.35f);
        p.t += dt;

        exhaust(p, ox, oy, oh, dt);

        //улетела за край кадра (с запасом на размер и шлейф) — или страховка по времени
        Sky.project(p.gx, p.gy, p.h);
        float m = Math.max(view.width, view.height) * 0.3f + p.w * 3f;
        if(p.t > 900f
            || (p.t > 60f && (Sky.px < view.x - m || Sky.px > view.x + view.width + m || Sky.py < view.y - m || Sky.py > view.y + view.height + m))){
            p.done = true;
        }
    }

    /** Выхлоп за кадр: облако у земли и шлейф через равные промежутки пути (на скорости — несколько за кадр, без дыр). */
    static void exhaust(Pod p, float ox, float oy, float oh, float dt){
        float low = Mathf.clamp(1f - p.h / (26f * p.sc));
        if(low > 0f && rand.chance(Math.min(1f, 1.6f * low * amount * dt))) groundBillow(p, 0.8f + low);

        //ось капсулы: от площадки вверх по пути; сопло и выхлоп — с обратной стороны (у посадки — тормозной факел вниз)
        float ax = Mathf.cosDeg(p.gamma) * p.hx, ay = Mathf.cosDeg(p.gamma) * p.hy, ah = Mathf.sinDeg(p.gamma);
        float moved = Mathf.len(Mathf.len(p.gx - ox, p.gy - oy), p.h - oh);
        //кольцо дыма почти полно (много площадок разом) — клубы реже, а не шлейф пропадает целиком (Sky.sparse)
        float step = (2.6f + p.v * 0.5f) / Math.max(0.25f, Math.min(amount, 2f)) * Sky.sparse();
        p.trailAcc += moved;
        int n = 0;
        while(p.trailAcc >= step && n < 6){
            p.trailAcc -= step;
            float f = moved > 0f ? Mathf.clamp(1f - p.trailAcc / moved) : 1f;
            float x = Mathf.lerp(ox, p.gx, f) - ax * 2f, y = Mathf.lerp(oy, p.gy, f) - ay * 2f, h = Math.max(0f, Mathf.lerp(oh, p.h, f) - ah * 2f);
            float hi = Mathf.clamp(h / (130f * p.sc));
            //белёсый выхлоп; на высоте клубы разносит шире и они редеют; тормозной след посадки — пожиже
            Sky.P s = Sky.smoke(x + rand.range(1f), y + rand.range(1f), h, rand.random(210f, 320f),
                2f + hi * 2f, rand.random(6.5f, 10f) * (1f + hi * 1.3f), rand.random(0.8f, 0.9f), (0.55f - hi * 0.2f) * (p.landing ? 0.75f : 1f));
            s.vx = rand.range(0.06f) - ax * p.v * 0.06f;
            s.vy = rand.range(0.06f) - ay * p.v * 0.06f;
            s.vh = -0.015f;
            s.dragH = 0.002f;
            s.drag = 0.02f;
            n++;
        }
        if(n == 6) p.trailAcc = 0f;
    }

    // ---------- курс в кампании ----------

    static void course(Pod p, float deg){
        p.hx = Mathf.cosDeg(deg);
        p.hy = Mathf.sinDeg(deg);
    }

    /** Взлёт: к сектору назначения пусковых площадок (его задают в их настройке), иначе общий курс. */
    /** Взлёт: курс к сектору назначения и профиль набора высоты по его дальности. */
    static void aim(Pod p){
        Sector cur = Vars.state.rules.sector, dst = cur == null ? null : cur.info.destination;
        course(p, bearing(cur, dst));
        p.prof = profile(cur, dst);
    }

    /**
     * Профиль набора высоты (по просьбе игрока): цель рядом — сразу на курс, далеко — долгий плавный набор. Дальность — угол
     * между секторами на глобусе в «шагах» между соседями (у Серпуло сектора мельче, у Эрекира крупнее — шаг свой).
     */
    static int profile(Sector from, Sector to){
        if(from == null || to == null || to == from || to.planet != from.planet || from.planet.sectors.size < 2) return profDefault;
        Vec3 a = from.tile.v, b = to.tile.v;
        float cos = Mathf.clamp(a.dot(b) / Math.max(a.len() * b.len(), 1e-6f), -1f, 1f);
        float ang = (float)Math.acos(cos);
        //шаг между соседями: сфера (4π) поровну на все сектора, сторона «квадрата» — корень площади
        float hop = (float)Math.sqrt(4f * Math.PI / from.planet.sectors.size);
        float f = Interp.smooth.apply(Mathf.clamp((ang / hop - nearHops) / (farHops - nearHops)));
        return Math.round(f * profN);
    }

    /**
     * Посадка: со стороны сектора, который шлёт сюда этот ресурс (из нескольких — кто шлёт больше всех; не шлёт никто —
     * кто шлёт хоть что-то). Отбор как у ванильного импорта (SectorInfo.eachImport). Считается раз на капсулу.
     */
    static float landHeading(Item item){
        Sector cur = Vars.state.rules.sector;
        if(cur == null) return heading;
        Sector best = null, any = null;
        float bestRate = 0f;
        Seq<Sector> all = cur.planet.sectors;
        for(int i = 0; i < all.size; i++){
            Sector s = all.get(i);
            Sector dest = s.info.destination;
            if(s == cur || dest == null || dest.info != cur.info || !s.hasBase() || !s.info.anyExports()) continue;
            if(any == null) any = s;
            //не getExport: тот на промахе дописывает в чужой export пустую запись
            SectorInfo.ExportStat st = item == null ? null : s.info.export.get(item);
            if(st != null && st.mean > bestRate){
                bestRate = st.mean;
                best = s;
            }
        }
        return bearing(cur, best != null ? best : any);
    }

    /**
     * Направление на другой сектор, как он лежит на глобусе: карта сектора — его проекция на плоскость (Sector.rect:
     * top — к северному полюсу, right — на восток; на виде планеты север вверху, восток справа, карта не зеркальна).
     * Хорда между центрами в этой плоскости — начальный курс по дуге большого круга.
     */
    static float bearing(Sector from, Sector to){
        if(from == null || to == null || to == from || to.planet != from.planet) return heading;
        Vec3 d = tmpV.set(to.tile.v).sub(from.tile.v);
        float x = d.dot(from.rect.right), y = d.dot(from.rect.top);
        if(Math.abs(x) + Math.abs(y) < 1e-6f) return heading;
        return (float)Math.toDegrees(Math.atan2(y, x));
    }

    // ---------- посадка ----------

    static void land(LandingPad.LandingPadBuild b){
        Pod p = landers.get(b.pos());
        PadRec r = rec(b);
        LandingPad block = (LandingPad)b.block;
        if(b.arriving == null){
            if(p != null && p.vanilla){
                //коснулась: дальше ваниль (капсула «разгружается» на площадке), от нас — пыль и выхлоп
                if(p.fin > 0.8f) groundBurst(p);
                landers.remove(b.pos());
                p = null;
            }
            //подлёт: следующая посадка скоро — капсула вылетает заранее (совсем впритык не стоит: хватит короткого пути)
            float e = eta(b, r);
            if(p == null){
                if(e > landPre || e < landMin || (r.burned && !r.sure)) return;
                p = lander(b, block, b.config, true);
                p.rem = Math.min(e + p.arr, p.dur);
                landers.put(b.pos(), p);
            }
            steer(p, e);
            if(p.abort){
                //площадка не дождётся этой капсулы: та падает рядом и сгорает (дальше живёт сама, см. Wrecks)
                r.burned = true;
                Wrecks.crash(p);
                landers.remove(b.pos());
                return;
            }
        }else{
            arriving.add(b);
            r.burned = false;
            float left = (1f - Mathf.clamp(b.arrivingTimer)) * Math.max(block.arrivalDuration, 1f);
            if(p == null){
                //прилёт без подлёта (не предсказали): короткий путь за ванильное время
                p = lander(b, block, b.arriving, false);
                p.rem = left;
                landers.put(b.pos(), p);
            }
            if(!p.vanilla){
                //подлёт стыкуется с ванильным прилётом: lag > 0 — капсула отстаёт, < 0 — залетела за стык
                p.vanilla = true;
                p.lag = p.rem - left;
                p.slope = 1f - p.s;
                p.span = Math.max(left, 1f);
            }
            //стык без скачка места и скорости: разница lag гаснет по кубику от темпа на стыке (slope = 1 − s) к нулю
            //с темпом 1 — касание ровно в ванильный момент
            float u = 1f - Mathf.clamp(left / p.span), u2 = u * u, u3 = u2 * u;
            p.rem = left + p.lag * (2f * u3 - 3f * u2 + 1f) + p.slope * p.span * (u3 - 2f * u2 + u);
            p.s = 1f - (p.lag * (6f * u2 - 6f * u) / p.span + p.slope * (3f * u2 - 4f * u + 1f));
        }
        p.seen = frame;
        if(dt > 0f) p.age += dt;
        float ox = p.gx, oy = p.gy, oh = p.h;
        place(p);
        if(dt > 0f) exhaust(p, ox, oy, oh, dt);
        drawPod(p);
    }

    static Pod lander(LandingPad.LandingPadBuild b, LandingPad block, Item item, boolean early){
        Pod p = new Pod();
        p.landing = true;
        p.x0 = b.x;
        p.y0 = b.y;
        p.arr = Math.max(block.arrivalDuration, 1f);
        p.dur = early ? p.arr + landPre : p.arr;
        p.len = early ? landLenLong : landLen;
        //как ваниль: докручивается к 0° — в момент касания стоит ровно, как её дальше рисует площадка
        p.rotAmp = (early ? 160f : 90f) + Mathf.randomSeedRange(b.id + (long)(clock / 60f), 50f);
        course(p, landHeading(item));
        setup(p, block.podRegion, block.size * Vars.tilesize);
        return p;
    }

    /**
     * Подлёт по прогнозу: темп времени капсулы s = (её запас до стыка + k)/(прогноз + k) — прогноз точный → 1, посадка
     * раньше → нагоняет (до ×2), откладывается → сбавляет, но не ниже landPace и может залететь за стык на landOver.
     * Если и так не дождаться (или прогноз пропал) — abort: в воздухе не стоит, а падает (Wrecks.crash) и в подлёт
     * уже не возвращается, чтобы не мигать вслед за прыгающим прогнозом.
     */
    static void steer(Pod p, float e){
        if(dt <= 0f) return;
        float ahead = p.rem - p.arr;
        p.lost = e == never ? p.lost + dt : 0f;
        p.abort = p.lost > 20f || (e != never && e > (ahead + landOver) / landPace + 10f);
        float want = e == never ? landPace : Mathf.clamp((ahead + 10f) / (e + 10f), landPace, 2f);
        p.s = Mathf.lerp(p.s, want, 1f - (float)Math.exp(-dt / 15f));
        p.rem = Math.max(p.arr * 0.3f, p.rem - dt * p.s);
    }

    /** Замеры площадки за кадр: приток воды (пока не идёт прилёт — он воду забирает) и темп разгрузки. */
    static PadRec rec(LandingPad.LandingPadBuild b){
        LandingPad block = (LandingPad)b.block;
        float w = block.consumeLiquid == null ? 0f : b.liquids.get(block.consumeLiquid);
        int it = b.items.total();
        PadRec r = recs.get(b.pos());
        if(r == null || r.build != b){
            r = new PadRec();
            r.build = b;
            recs.put(b.pos(), r);
        }else if(dt > 0f){
            //полный бак притока не показывает
            if(b.arriving == null && w < block.liquidCapacity - 1f) r.water.add(Math.max(0f, w - r.liquid), dt);
            else r.water.cut();
            //только пока было что разгружать (пустая площадка — не «разгрузка 0»); после касания предметов разом прибавилось — не замер
            if(r.items > 0 && it > 0 && it <= r.items) r.unload.add(r.items - it, dt);
            else r.unload.cut();
        }
        r.liquid = w;
        r.items = it;
        r.seen = frame;
        return r;
    }

    /**
     * Через сколько тиков площадка начнёт ванильный прилёт — те же условия, что в LandingPadBuild.updateTile:
     * остыла (cooldown·cooldownTime — точно), воды ≥ consumeLiquidAmount (по замеру притока), пуста (по замеру разгрузки);
     * если ни воды, ни разгрузки ждать не надо, прогноз верный (r.sure) — остались одни таймеры,
     * в кампании ещё таймер импорта предмета (точно: копится на itemCapacity / (темп/60) кадров) и очередь — из готовых
     * площадок с тем же предметом садится та, у кого priority меньше. never — не предвидится.
     */
    static float eta(LandingPad.LandingPadBuild b, PadRec r){
        LandingPad block = (LandingPad)b.block;
        if(b.config == null || !b.enabled) return never;
        boolean fake = b.isFake();
        if(!fake && (!Vars.state.isCampaign() || Vars.state.getPlanet().campaignRules.legacyLaunchPads)) return never;
        float t = b.cooldown * block.cooldownTime;
        r.sure = true;
        //(с читами вода не нужна — ваниль считает эффективность 1)
        if(block.consumeLiquid != null && !b.cheating()){
            float need = block.consumeLiquidAmount - b.liquids.get(block.consumeLiquid);
            if(need > 0f){
                r.sure = false;
                float rate = r.water.slow();
                t = Math.max(t, rate > 1e-3f ? need / rate : never);
            }
        }
        int items = b.items.total();
        if(items > 0){
            r.sure = false;
            float rate = r.unload.slow();
            t = Math.max(t, rate > 1e-3f ? items / rate : never);
        }
        if(t == never || fake) return t;

        SectorInfo info = Vars.state.rules.sector.info;
        float rate = info.getImportRate(Vars.state.getPlanet(), b.config);
        if(rate <= 0f) return never;
        float timer = Math.min(info.importCooldownTimers.get(b.config, 0f), 1f);
        //+ кадр: готовая площадка встаёт в очередь, садится на следующем
        t = Math.max(t, (1f - timer) * block.itemCapacity / (rate / 60f)) + Math.max(Time.delta, 1f);
        return first(b, t) ? t : never;
    }

    /** Будет ли площадка первой в ванильной очереди на свой предмет к моменту t (меньший priority среди готовых). */
    static boolean first(LandingPad.LandingPadBuild b, float t){
        if(padBlocks == null){
            padBlocks = new Seq<>();
            for(Block bl : Vars.content.blocks()){
                if(bl instanceof LandingPad lp) padBlocks.add(lp);
            }
        }
        TeamData data = Vars.state.teams.get(b.team);
        for(int i = 0; i < padBlocks.size; i++){
            Seq<Building> all = data.getBuildings(padBlocks.get(i));
            for(int j = 0; j < all.size; j++){
                if(!(all.get(j) instanceof LandingPad.LandingPadBuild o) || o == b || o.config != b.config || o.arriving != null) continue;
                if(o.priority >= b.priority || !o.enabled) continue;
                LandingPad ob = (LandingPad)o.block;
                if(o.cooldown * ob.cooldownTime > t) continue;
                //успеет ли соседка разгрузиться и налить воды к этому моменту (по самому быстрому из её замеров)
                PadRec or = recs.get(o.pos());
                int left = o.items.total();
                if(left > 0 && (or == null || or.unload.fast() * t < left)) continue;
                if(ob.consumeLiquid != null && !o.cheating()){
                    float need = ob.consumeLiquidAmount - o.liquids.get(ob.consumeLiquid);
                    if(need > 0f && (or == null || or.water.fast() * t < need)) continue;
                }
                return false;
            }
        }
        return true;
    }

    /**
     * Точка посадочного пути по оставшемуся времени rem: профиль v(τ) = vf + (v0 − vf)·(1 − τ)^p по доле τ всего полёта
     * (см. landLen): тормозит с входа, к касанию мягко. На подлёте скорость ещё ×s (капсула ждёт или нагоняет прогноз).
     */
    static void place(Pod p){
        float fin = Mathf.clamp(1f - p.rem / p.dur);
        float u = 1f - fin;
        //у модовых площадок с долгим прилётом конечная скорость не больше половины средней — иначе капсула бы разгонялась
        float vf = Math.min(landVf, 0.5f * p.len / p.dur);
        float v0 = vf + (p.len / p.dur - vf) * (landP + 1f);
        float up = (float)Math.pow(u, landP);
        //пройдено от входа: dur·∫v dτ
        float done = p.dur * (vf * fin + (v0 - vf) * (1f - up * u) / (landP + 1f));
        float l = Math.max(0f, p.len - done);
        p.vr = (vf + (v0 - vf) * up) * p.s;
        at(p, l);
        p.fin = fin;
        p.t = fin * p.dur;
        //докручивается вместе с путём: на торможении вращение стихает, к касанию стоит ровно (как её дальше рисует площадка)
        p.rot = p.rotAmp * l / p.len;
    }

    // ---------- отрисовка капсулы ----------

    static void drawPod(Pod p){
        float ax = Mathf.cosDeg(p.gamma) * p.hx, ay = Mathf.cosDeg(p.gamma) * p.hy, ah = Mathf.sinDeg(p.gamma);
        //посадка проявляется в начале захода (короткий путь — часто уже в кадре): вместе с ней и тень
        //(подлёт, начатый с середины пути, — за 20 тиков)
        float fade = p.landing
            ? Interp.smooth.apply(Mathf.clamp(p.fin / 0.12f)) * Interp.smooth.apply(Mathf.clamp(p.age / 20f))
            : 1f;
        //у самого объектива — растворяется (на этом пути не бывает, страховка)
        float alpha = Mathf.clamp((Sky.kMax - Sky.depth(p.h)) * 8f) * fade;
        //тяга: взлёт — разгорается за 0.4 с; посадка — тормозной факел, сильнее на входе, к касанию на «зависании»,
        //последние тики гаснет (двигатель глушат при касании, факел не обрывается разом)
        float thr = p.landing
            ? (0.45f + 0.55f * (float)Math.sqrt(1f - p.fin)) * Mathf.clamp(p.rem / 8f)
            : Mathf.clamp(p.t / 25f);
        float flick = 0.85f + 0.15f * Mathf.sin(Time.time * 1.7f + p.x0) + rand.range(0.06f);

        float hr = p.h / p.sc;
        podShadow(p.region, p.gx, p.gy, p.h, p.sc, p.w, p.hh, p.rot, fade);

        if(alpha <= 0f) return;

        float s0 = Sky.project(p.gx, p.gy, p.h);
        float bx = Sky.px, by = Sky.py;
        //видимый размер растёт сильнее, чем дала бы высота (до ванильных ~2.3×): путь невысокий, а «приближение к камере»
        //должно читаться как в ванили; положение — честная перспектива (с ней и паралакс)
        float sv = Math.min(1f + (s0 - 1f) * 2.4f, 2.6f);
        boolean night = Vars.state.rules.lighting && Vars.state.rules.ambientLight.a > 0.01f;
        float zS = night ? zStarNight : zStar, zF = night ? zFlameNight : zFlame, zP = night ? zPodNight : zPod;

        //огни — ванильная звезда: свечение + 4 луча, крутятся с капсулой. Как в ванили: длина 40·(rad + scale − 1),
        //rad — горб по времени (вспышка на отрыве / при торможении), scale — видимый размер капсулы
        float env = p.landing
            ? 0.15f + Interp.pow5Out.apply(Mathf.slope(p.fin))
            : 0.2f + Mathf.slope(Mathf.clamp(p.t / 120f));
        float rad = env + sv - 1f;
        //огни и факел висят высоко — общим сдвигом их в воду не отражаем (отражение вышло бы прямо под капсулой).
        //У земли (касание, отрыв) отражение честное — маска плавно сходит
        float noRefl = alpha * Mathf.clamp((hr - 4f) / 18f);
        float mr = 45f * rad + 24f;
        Reflections.noReflect(bx, by, mr, noRefl);
        if(p.mx == p.mx) Reflections.noReflect(p.mx, p.my, mr, noRefl);
        p.mx = bx;
        p.my = by;
        Draw.z(zS);
        Fill.light(bx, by, 10, 25f * rad, tmp.set(Pal.engine).a(alpha), tmp2.set(Pal.engine).a(0f));
        Draw.color(Pal.engine, alpha);
        for(int i = 0; i < 4; i++){
            Drawf.tri(bx, by, 6f, 40f * rad, i * 90f + p.rot);
        }

        //факел: от сопла вниз по оси (на экране — к «своей земле», т. е. к центру кадра)
        float len = (11f + 6f * flick) * (0.5f + 0.5f * thr);
        Sky.project(p.gx - ax * len, p.gy - ay * len, Math.max(0f, p.h - ah * len));
        //длину факела на экране — под видимый размер капсулы
        float dx = (Sky.px - bx) * sv / s0, dy = (Sky.py - by) * sv / s0, dl = Mathf.len(dx, dy);
        float tx = bx + dx, ty = by + dy;
        TextureRegion soft = Puffs.soft();
        Reflections.noReflect(bx + dx * 0.6f, by + dy * 0.6f, dl * 0.7f + 14f, noRefl);

        Draw.blend(Blending.additive);
        Draw.z(zF);
        if(dl > 0.5f){
            float nx = -dy / dl, ny = dx / dl;
            float wd = 3f * sv * flick;
            Draw.color(1f, 0.5f, 0.18f, 0.75f * alpha * thr);
            Fill.tri(bx + nx * wd, by + ny * wd, bx - nx * wd, by - ny * wd, tx, ty);
            Draw.color(1f, 0.93f, 0.7f, 0.9f * alpha * thr);
            Fill.tri(bx + nx * wd * 0.45f, by + ny * wd * 0.45f, bx - nx * wd * 0.45f, by - ny * wd * 0.45f, bx + dx * 0.55f, by + dy * 0.55f);
        }
        Draw.color(1f, 0.95f, 0.8f, 0.85f * alpha * thr);
        Draw.rect(soft, bx, by, 6f * sv, 6f * sv);
        //вспышка отрыва
        if(!p.landing && p.t < 24f){
            float f = 1f - p.t / 24f;
            Draw.z(zStar);
            Draw.color(1f, 0.75f, 0.45f, 0.5f * f * f);
            Draw.rect(soft, p.x0, p.y0, p.padSize * 3f, p.padSize * 3f);
        }
        Draw.blend();
        if(Vars.state.rules.lighting){
            //светим землю только пока капсула у самой земли (отрыв, касание): факел в паре метров от площадки.
            //Выше — ни круга вокруг капсулы, ни пятна под ней; саму капсулу ночью видно и так — она над темнотой
            float near = Mathf.clamp(1f - hr / 40f);
            if(near > 0f){
                tmp.set(1f, 0.62f, 0.3f, 1f);
                Drawf.light(bx, by, 60f * sv * (0.6f + 0.4f * thr), tmp, 0.9f * alpha * near);
                Drawf.light(p.x0, p.y0, p.padSize * 4f, tmp, 0.8f * near * thr);
            }
        }

        //корпус — плоский спрайт, как у ванили (только на своей высоте). Ночью он над темнотой — сами притемняем:
        //неосвещённый корпус тёмный, факел под ним чуть подсвечивает
        Draw.z(zP);
        float lit = night ? Mathf.clamp(1f - Vars.state.rules.ambientLight.a * 0.75f + 0.15f * thr) : 1f;
        Draw.color(lit, lit, lit, alpha);
        Draw.rect(p.region, bx, by, p.w * sv, p.hh * sv, p.rot);
        Draw.color();

        mirrorPod(p, alpha, thr, sv, s0, dx, dy);
    }

    /** Тень на земле: уходит по солнцу, растёт и размывается с высотой. */
    static void podShadow(TextureRegion region, float gx, float gy, float h, float sc, float w, float hh, float rot, float fade){
        float hr = h / sc;
        float sh = Mathf.clamp(1f - hr / 220f);
        if(sh <= 0f) return;
        float blur = Mathf.clamp(hr / 110f);
        float sx = gx + sunX * h * 0.5f, sy = gy + sunY * h * 0.5f;
        float grow = 1f + hr / 160f;
        Draw.z(zShadow);
        Draw.color(0f, 0f, 0f, 0.42f * sh * (1f - blur) * fade);
        Draw.rect(region, sx, sy, w * grow, hh * grow, rot);
        Draw.color(0f, 0f, 0f, 0.4f * sh * (0.35f + 0.65f * blur) * fade);
        Draw.rect(Puffs.soft(), sx, sy, w * grow * 1.35f, w * grow * 1.35f);
    }

    /**
     * Отражение летящей капсулы в воде (0.6.0). Зеркальная точка — на той же глубине под водой, что высота над ней:
     * она дальше от камеры, поэтому отражение МЕНЬШЕ и сдвинуто К ЦЕНТРУ экрана (сама капсула — от центра), плюс общий
     * сдвиг отражений вниз. Факел в отражении смотрит в обратную сторону (сопло обращено к поверхности воды).
     */
    static void mirrorPod(Pod p, float alpha, float thr, float sv, float s0, float dx, float dy){
        if(!Reflections.active()) return;
        float k = Mathf.clamp(p.h / Sky.camH, 0f, Sky.kMax);
        float sm = 1f / (1f + k);
        float rx = Sky.cx + (p.gx - Sky.cx) * sm, ry = Sky.cy + (p.gy - Sky.cy) * sm - Reflections.shift;
        //видимый размер — тем же преувеличением, что у капсулы (×2.4 у неё), но мягче: вниз оно быстро съедает спрайт
        float svm = Math.max(1f - (1f - sm) * 1.6f, 0.3f);
        Reflections.mirror(p.region, rx, ry, p.w * svm, p.hh * svm, p.rot, tmp.set(1f, 1f, 1f, alpha * 0.9f).toFloatBits());
        float f = svm / Math.max(sv, 0.01f);
        Reflections.mirrorLight(rx, ry, 9f * svm + 5f, alpha * (0.35f + 0.55f * thr));
        Reflections.mirrorLight(rx - dx * 0.6f * f, ry - dy * 0.6f * f, Mathf.len(dx, dy) * 0.5f * f + 4f, alpha * thr * 0.6f);
    }

    // ---------- капсула на пусковой площадке ----------

    static void drawPad(Building b){
        TextureRegion r = podOf(b.block);
        float since = clock - launched.get(b.pos(), -1e9f);
        float f = since >= padHide + padFade || since < 0f ? 1f : Mathf.clamp((since - padHide) / padFade);
        if(f <= 0f) return;
        //новая капсула после пуска просто проявляется на месте
        Draw.z(zPadPod);
        Draw.color(1f, 1f, 1f, f);
        Draw.rect(r, b.x, b.y);
        Draw.color();
    }
}
