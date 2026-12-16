package shadersmod;

import arc.Core;
import arc.math.Mathf;
import arc.scene.ui.layout.Table;
import mindustry.Vars;
import mindustry.gen.Icon;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.SettingsMenuDialog.SettingsTable;

/**
 * Настройки мода: ключи, пресеты и раздел в «Настройках».
 * Все ползунки — целые (так хранит SliderSetting); в дробь переводит PostFx при чтении.
 * Значения по умолчанию = стиль «Яркий» + качество «Высокое», поэтому «Сбросить» в разделе возвращает их.
 */
final class FxSettings{
    static final String
    enabled = "sfx-enabled",
    bloom = "sfx-bloom",
    radius = "sfx-bloom-radius",
    threshold = "sfx-bloom-threshold",
    sceneGlow = "sfx-scene-glow",
    stars = "sfx-stars",
    starLength = "sfx-star-length",
    starRays = "sfx-star-rays",
    starAngle = "sfx-star-angle",
    exposure = "sfx-exposure",
    contrast = "sfx-contrast",
    saturation = "sfx-saturation",
    toning = "sfx-toning",
    vignette = "sfx-vignette",
    quality = "sfx-quality",
    shards = "sfx-shards",
    shardLife = "sfx-shard-life",
    reflect = "sfx-reflect",
    ripple = "sfx-ripple",
    trails = "sfx-trails",
    items = "sfx-items",
    casings = "sfx-casings",
    placeFx = "sfx-place",
    smoke = "sfx-damage-smoke",
    glow = "sfx-glow",
    deaths = "sfx-deaths",
    drips = "sfx-drips",
    weather = "sfx-weather",
    reactors = "sfx-reactors",
    launch = "sfx-launch",
    skyLimit = "sfx-sky-limit",
    waves = "sfx-waves",
    shadows = "sfx-shadows",
    unitShadows = "sfx-unit-shadows",
    shadowLength = "sfx-shadow-length",
    shadowSun = "sfx-shadow-sun",
    flash = "sfx-flash",
    lampShadows = "sfx-lamp-shadows",
    relief = "sfx-relief",
    fireSmoke = "sfx-fire-smoke",
    smelters = "sfx-smelters",
    drills = "sfx-drills",
    plants = "sfx-plants",
    generators = "sfx-generators",
    nodes = "sfx-nodes",
    assemble = "sfx-assemble",
    treads = "sfx-treads",
    blasts = "sfx-blasts",
    shields = "sfx-shields",
    refract = "sfx-refract",
    turretHeat = "sfx-turret-heat",
    driver = "sfx-driver",
    repair = "sfx-repair",
    boost = "sfx-overdrive",
    shock = "sfx-shockwave",
    coreFx = "sfx-core",
    decor = "sfx-decor";

    // Пресеты двумя рядами (0.5.6, отзыв: «сделай пресеты для уровней качества»): каждый ключ — ровно в одном ряду,
    // поэтому ряды не перетирают друг друга. «Качество» — только то, что стоит кадров: разрешение и ширина свечения,
    // отражения, количество частиц. «Стиль» — только вид: сила/порог свечения, лучи, цвет, виньетка.

    /** Ряд «Стиль»: порядок значений в style*. */
    static final String[] styleKeys = {bloom, threshold, sceneGlow, stars, starLength, starRays, starAngle,
        exposure, contrast, saturation, toning, vignette, glow, shadowLength};
    // свечение%, порог%, свечение сцены%, лучи%, длина лучей%, осей лучей, угол°,
    // экспозиция%, контраст%, насыщенность%, тонирование%, виньетка%, свечение тория/сплава%.
    // «Яркий»: широкое свечение, тёплый свет/индиго-тени, тёмные углы (замер: углы в 2–4 раза темнее центра).
    // 0.5.5 (отзыв: «почти все постройки и юниты сильно светятся», «крест свечения убрать вообще»): свечение 170→120,
    // порог сцены 86→90, свечение сцены 30→20, и свечение кладётся «экраном» (sfx-composite.frag): светлые постройки/юниты
    // не выбеливаются. Замер стенда (stage 11, добавка вкл−выкл): в 2.5–3 раза меньше.
    // 0.5.6: лучи вернулись настройкой, но по умолчанию выключены (сила 0); длина/оси/угол — как были в 0.5.4 (там сила 90)
    static final int[] styleVivid = {120, 90, 20, 0, 60, 2, 0, 100, 112, 112, 55, 60, 100, 100};
    static final int[] styleSoft = {70, 94, 10, 0, 60, 2, 0, 100, 104, 104, 25, 30, 60, 100};

    /** Ряд «Качество»: порядок значений в qualityLevels[i]. */
    static final String[] qualityKeys = {radius, quality, reflect, ripple, shards, shardLife,
        trails, items, casings, placeFx, smoke, deaths, drips, weather, reactors, launch, skyLimit, waves, shadows,
        flash, lampShadows, relief, unitShadows, fireSmoke, smelters, drills, plants, generators, nodes, assemble, treads, blasts,
        shields, refract, turretHeat, driver, repair, boost, shock, coreFx, decor};
    // уровней свечения (ширина), разрешение свечения 0=1/4 1=1/2, отражения%, рябь%, осколки%, жизнь осколков (с),
    // следы двигателей%, ресурсы из построек%, гильзы%, частицы стройки%, дым повреждённых%, особые смерти%,
    // стекание жидкостей%, атмосфера погоды%, дым перегретых реакторов%, запуск капсул%, лимит клубов дыма (шт., 0.5.9),
    // волны на воде% (0.6.0), сила теней% (0.7.0; на «Низком» выключены). Длина теней — в ряду «Стиль».
    // свет вспышек%, тени от источников света, подсветка граней% (0.9; на «Низком» выключены), тени юнитов% (там же;
    // «выкл» — ванильные), дым пожаров% (0.10), эффекты плавилен% и буров% (0.11), заводов% и генераторов% (0.12), узлов% (0.14), сборки юнитов% (0.15), следов гусениц% (0.15), взрывов реакторов% (0.16; «выкл» — ванильные),
    // щитов%, преломления под щитом%, накала турелей%, масс-катапульт% (0.16; преломление на «Низком» выключено),
    // ремонта%, ускорения%, ударной башни%, ядра%, мелочей% (0.16).
    // «Ультра»: запуск капсул 200% — до пресетов ползунок мог стоять на 200, и «Ультра» со 100% «съела» длинный
    // дымовой шлейф площадок (0.5.6 → 0.5.8; на 200% клубы шлейфа вдвое гуще и сливаются в сплошную полосу).
    // «Высокое» = прежние умолчания. Низкое — для телефона: свечение в 1/4 экрана и 3 уровня, без отражений, частиц ~треть
    static final int[][] qualityLevels = {
        {3, 0, 0, 0, 30, 2, 40, 30, 30, 30, 30, 40, 30, 40, 50, 60, 1500, 40, 0, 0, 0, 0, 0, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 0, 40, 40, 40, 40, 40, 40, 40},
        {4, 0, 70, 60, 60, 3, 70, 60, 60, 60, 60, 70, 60, 70, 80, 100, 3000, 70, 100, 70, 100, 100, 100, 70, 70, 70, 70, 70, 70, 70, 70, 70, 70, 100, 70, 70, 70, 70, 70, 70, 70},
        {5, 1, 100, 100, 100, 4, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 4000, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100},
        {6, 1, 100, 100, 150, 6, 150, 150, 150, 150, 150, 150, 150, 150, 150, 200, 10000, 150, 100, 100, 100, 100, 100, 150, 150, 150, 150, 150, 150, 150, 150, 150, 150, 100, 150, 150, 150, 150, 150, 150, 150}};
    static final String[] qualityNames = {"sfx.preset.low", "sfx.preset.medium", "sfx.preset.high", "sfx.preset.ultra"};
    /** Уровень по умолчанию — «Высокое». */
    static final int defaultQuality = 2;

    /** Все ключи (для полного сброса в migrate). */
    static final String[] keys = concat(styleKeys, qualityKeys);

    private FxSettings(){}

    static int def(String key){
        for(int i = 0; i < styleKeys.length; i++){
            if(styleKeys[i].equals(key)) return styleVivid[i];
        }
        for(int i = 0; i < qualityKeys.length; i++){
            if(qualityKeys[i].equals(key)) return qualityLevels[defaultQuality][i];
        }
        return 0;
    }

    static String[] concat(String[] a, String[] b){
        String[] r = new String[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    static int get(String key){
        return Core.settings.getInt(key, def(key));
    }

    /** Лимит клубов дыма «в высоте» (шлейфы капсул, дым реакторов) — размер кольца Sky. */
    static int skyLimit(){
        return Mathf.clamp(get(skyLimit), 1000, 20000);
    }

    static boolean on(){
        return Core.settings.getBool(enabled, true);
    }

    static void apply(String[] keys, int[] values){
        for(int i = 0; i < keys.length; i++){
            Core.settings.put(keys[i], values[i]);
        }
    }

    /** true — все ползунки ряда стоят ровно как в пресете (кнопка подсвечена). Подвинул хоть один — подсветка гаснет. */
    static boolean matches(String[] keys, int[] values){
        for(int i = 0; i < keys.length; i++){
            if(get(keys[i]) != values[i]) return false;
        }
        return true;
    }

    /** Ревизия умолчаний: поднимать при каждой правке styleVivid / qualityLevels[defaultQuality]. Клиент (Monolith) при загрузке пишет
     *  значения по умолчанию в settings.bin, поэтому без сброса у уже ставивших мод остались бы старые числа.
     *  Сбрасываем только то, что в ревизии поменялось, — остальные ползунки игрока не трогаем. */
    static final String defaultsRevKey = "sfx-defaults-rev";
    static final int defaultsRev = 3;
    /** Ревизия 3 (0.5.5): свечение слабее, лучи выключены (в 0.5.4 сила лучей по умолчанию была 90).
     *  0.5.5 ключи лучей просто удаляла, 0.5.6 их снова читает с умолчанием 0 — ревизию поднимать не нужно. */
    static final String[] rev3 = {bloom, threshold, sceneGlow, stars, starLength, starRays, starAngle};

    /** Вызывать ДО build(): sliderPref читает сохранённое значение сразу при построении. */
    static void migrate(){
        seedQuality();
        int rev = Core.settings.getInt(defaultsRevKey, 0);
        if(rev >= defaultsRev) return;
        for(String k : rev < 2 ? keys : rev3) Core.settings.remove(k);
        Core.settings.put(defaultsRevKey, defaultsRev);
    }

    /**
     * Новые ползунки ряда «Качество» (0.5.9 — лимит клубов дыма, 0.6.0 — волны): у ставивших мод раньше их нет в настройках,
     * и без засева они встали бы на умолчание «Высокого», а кнопка выбранного пресета (например «Ультра») погасла бы.
     * Каждый недостающий берём из пресета, с которым совпадает больше всего уже сохранённых ползунков качества.
     * Свежая установка (не сохранено ни одного) — ничего не пишем: и так стоят умолчания.
     */
    static void seedQuality(){
        int n = qualityKeys.length, saved = 0;
        boolean[] has = new boolean[n];
        for(int i = 0; i < n; i++){
            has[i] = Core.settings.has(qualityKeys[i]);
            if(has[i]) saved++;
        }
        if(saved == n || saved == 0) return;
        //при равенстве — «Высокое» (умолчание)
        int best = defaultQuality, bestHits = hits(defaultQuality, has);
        for(int r = 0; r < qualityLevels.length; r++){
            int h = hits(r, has);
            if(h > bestHits){
                bestHits = h;
                best = r;
            }
        }
        for(int i = 0; i < n; i++){
            if(!has[i]) Core.settings.put(qualityKeys[i], qualityLevels[best][i]);
        }
    }

    static int hits(int row, boolean[] has){
        int h = 0;
        for(int i = 0; i < has.length; i++){
            if(has[i] && get(qualityKeys[i]) == qualityLevels[row][i]) h++;
        }
        return h;
    }

    static void build(){
        Vars.ui.settings.addCategory(Core.bundle.get("sfx.category", "VFX+"), Icon.star, t -> {
            t.checkPref(enabled, true);
            t.pref(new PresetSetting("sfx-quality-presets", true));
            t.pref(new PresetSetting("sfx-style-presets", false));

            //0.6.0 (отзыв: «заменить % на что-то более ясное»): вместо процентов — слово и множитель от обычного
            //(«больше ×1.5»), а у ползунков с потолком — доля «из 100»; где есть единица — она (сек, лучей, клубов)
            t.pref(new Header("sfx-header-bloom"));
            t.sliderPref(bloom, def(bloom), 0, 300, 10, FxSettings::power);
            t.sliderPref(radius, def(radius), 3, 6, 1, v -> Core.bundle.get("sfx.radius." + v, String.valueOf(v)));
            t.sliderPref(threshold, def(threshold), 20, 100, 2, FxSettings::threshold);
            t.sliderPref(sceneGlow, def(sceneGlow), 0, 100, 5, FxSettings::share);
            t.sliderPref(quality, def(quality), 0, 1, 1, v -> Core.bundle.get(v == 0 ? "sfx.quality.low" : "sfx.quality.high"));

            t.pref(new Header("sfx-header-stars"));
            t.sliderPref(stars, def(stars), 0, 200, 5, FxSettings::power);
            t.sliderPref(starLength, def(starLength), 10, 100, 5, FxSettings::length);
            t.sliderPref(starRays, def(starRays), 2, 4, 1, v -> Core.bundle.get("sfx.rays." + v, String.valueOf(v * 2)));
            t.sliderPref(starAngle, def(starAngle), 0, 90, 15, v -> v + "°");

            t.pref(new Header("sfx-header-color"));
            t.sliderPref(exposure, def(exposure), 50, 200, 5, v -> neutral(v, "sfx.w.brighter", "sfx.w.darker"));
            t.sliderPref(contrast, def(contrast), 50, 200, 2, v -> neutral(v, "sfx.w.higher", "sfx.w.lower"));
            t.sliderPref(saturation, def(saturation), 0, 200, 4, v -> v == 0 ? Core.bundle.get("sfx.w.grey") : neutral(v, "sfx.w.vivid", "sfx.w.pale"));
            t.sliderPref(toning, def(toning), 0, 100, 5, FxSettings::share);
            t.sliderPref(vignette, def(vignette), 0, 100, 5, FxSettings::share);

            t.pref(new Header("sfx-header-world"));
            t.sliderPref(shards, def(shards), 0, 200, 10, FxSettings::count);
            t.sliderPref(shardLife, def(shardLife), 1, 10, 1, v -> v + " " + Core.bundle.get("sfx.seconds"));
            t.sliderPref(reflect, def(reflect), 0, 200, 10, FxSettings::power);
            t.sliderPref(ripple, def(ripple), 0, 200, 10, v -> v == 0 ? Core.bundle.get("sfx.w.calm") : power(v));
            t.sliderPref(waves, def(waves), 0, 200, 10, FxSettings::count);

            t.pref(new Header("sfx-header-shadows"));
            t.sliderPref(shadows, def(shadows), 0, 200, 10, FxSettings::power);
            t.sliderPref(unitShadows, def(unitShadows), 0, 200, 10, FxSettings::power);
            t.sliderPref(shadowLength, def(shadowLength), 30, 200, 10, v -> v == 100 ? Core.bundle.get("sfx.w.usual") : neutral(v, "sfx.w.longer", "sfx.w.shorter"));
            t.checkPref(shadowSun, true);

            t.pref(new Header("sfx-header-lights"));
            t.sliderPref(flash, def(flash), 0, 200, 10, FxSettings::power);
            t.sliderPref(lampShadows, def(lampShadows), 0, 100, 10, FxSettings::share);
            t.sliderPref(relief, def(relief), 0, 200, 10, FxSettings::power);

            t.pref(new Header("sfx-header-detail"));
            t.sliderPref(trails, def(trails), 0, 200, 10, FxSettings::count);
            t.sliderPref(items, def(items), 0, 200, 10, FxSettings::count);
            t.sliderPref(casings, def(casings), 0, 200, 10, FxSettings::count);
            t.sliderPref(placeFx, def(placeFx), 0, 200, 10, FxSettings::count);
            t.sliderPref(smoke, def(smoke), 0, 200, 10, FxSettings::count);
            t.sliderPref(fireSmoke, def(fireSmoke), 0, 200, 10, FxSettings::count);

            t.pref(new Header("sfx-header-stage4"));
            t.sliderPref(glow, def(glow), 0, 200, 10, FxSettings::power);
            t.sliderPref(deaths, def(deaths), 0, 200, 10, FxSettings::count);
            t.sliderPref(drips, def(drips), 0, 200, 10, FxSettings::count);
            t.sliderPref(treads, def(treads), 0, 200, 10, FxSettings::count);
            t.sliderPref(weather, def(weather), 0, 200, 10, FxSettings::count);

            t.pref(new Header("sfx-header-machines"));
            t.sliderPref(smelters, def(smelters), 0, 200, 10, FxSettings::count);
            t.sliderPref(drills, def(drills), 0, 200, 10, FxSettings::count);
            t.sliderPref(plants, def(plants), 0, 200, 10, FxSettings::count);
            t.sliderPref(generators, def(generators), 0, 200, 10, FxSettings::count);
            t.sliderPref(nodes, def(nodes), 0, 200, 10, FxSettings::count);
            t.sliderPref(assemble, def(assemble), 0, 200, 10, FxSettings::count);
            t.sliderPref(reactors, def(reactors), 0, 200, 10, FxSettings::count);
            t.sliderPref(blasts, def(blasts), 0, 200, 10, FxSettings::count);
            t.sliderPref(shields, def(shields), 0, 200, 10, FxSettings::count);
            t.sliderPref(refract, def(refract), 0, 200, 10, FxSettings::power);
            t.sliderPref(turretHeat, def(turretHeat), 0, 200, 10, FxSettings::power);
            t.sliderPref(driver, def(driver), 0, 200, 10, FxSettings::count);
            t.sliderPref(repair, def(repair), 0, 200, 10, FxSettings::count);
            t.sliderPref(boost, def(boost), 0, 200, 10, FxSettings::power);
            t.sliderPref(shock, def(shock), 0, 200, 10, FxSettings::power);
            t.sliderPref(coreFx, def(coreFx), 0, 200, 10, FxSettings::power);
            t.sliderPref(decor, def(decor), 0, 200, 10, FxSettings::count);
            t.sliderPref(launch, def(launch), 0, 200, 10, FxSettings::count);
            t.sliderPref(skyLimit, def(skyLimit), 1000, 20000, 500, v -> v + " " + Core.bundle.get("sfx.puffs"));
        });
    }

    /** Множитель от «обычного» (100): 150 → «1.5», 125 → «1.25», 200 → «2». */
    static String mul(int v){
        int whole = v / 100, frac = v % 100;
        if(frac == 0) return String.valueOf(whole);
        if(frac % 10 == 0) return whole + "." + frac / 10;
        return whole + "." + (frac < 10 ? "0" : "") + frac;
    }

    /** Слово по множителю m: пороги ≤0.35, ≤0.65, ≤0.9, ≤1.1, ≤1.6, ≤2.2, дальше — последнее слово. */
    static String word(String prefix, int v){
        int i = v <= 35 ? 0 : v <= 65 ? 1 : v <= 90 ? 2 : v <= 110 ? 3 : v <= 160 ? 4 : v <= 220 ? 5 : 6;
        return Core.bundle.get(prefix + i);
    }

    /** «Сколько» (частицы, следы, волны…): «выкл» / «больше ×1.5». */
    static String count(int v){
        return v <= 0 ? Core.bundle.get("sfx.off") : word("sfx.w.count.", v) + " ×" + mul(v);
    }

    /** «Насколько сильно» (свечение, отражения, рябь…): «выкл» / «сильнее ×1.2». */
    static String power(int v){
        return v <= 0 ? Core.bundle.get("sfx.off") : word("sfx.w.power.", v) + " ×" + mul(v);
    }

    /** Ползунок с потолком 100 (тонирование, виньетка, свечение сцены): «средне (55 из 100)». */
    static String share(int v){
        if(v <= 0) return Core.bundle.get("sfx.off");
        int i = v <= 15 ? 0 : v <= 35 ? 1 : v <= 65 ? 2 : v <= 85 ? 3 : 4;
        return Core.bundle.get("sfx.w.share." + i) + " (" + v + " " + Core.bundle.get("sfx.of100") + ")";
    }

    /** Длина лучей 10..100: «длинные (60 из 100)». */
    static String length(int v){
        int i = v <= 30 ? 0 : v <= 65 ? 1 : v <= 85 ? 2 : 3;
        return Core.bundle.get("sfx.w.len." + i) + " (" + v + " " + Core.bundle.get("sfx.of100") + ")";
    }

    /** Порог: что начинает светиться. «только яркое (90 из 100)». */
    static String threshold(int v){
        int i = v <= 50 ? 0 : v <= 80 ? 1 : v <= 94 ? 2 : 3;
        return Core.bundle.get("sfx.w.thr." + i) + " (" + v + " " + Core.bundle.get("sfx.of100") + ")";
    }

    /** Цвет, где 100 — как в игре: «ярче ×1.2» / «как в игре» / «темнее ×0.8». */
    static String neutral(int v, String up, String down){
        if(v == 100) return Core.bundle.get("sfx.w.asgame");
        return Core.bundle.get(v > 100 ? up : down) + " ×" + mul(v);
    }

    /** Подзаголовок группы. Через Setting, а не сырой table.add — иначе ломается поиск по настройкам в клиенте. */
    static class Header extends SettingsTable.Setting{
        Header(String name){
            super(name);
        }

        @Override
        public void add(SettingsTable table){
            table.row();
            table.add(title).color(Pal.accent).padTop(12f).left().row();
        }
    }

    /** Ряд кнопок пресетов («Качество» или «Стиль»): пишут значения своего ряда и перестраивают раздел, чтобы ползунки
     *  сразу показали новые числа. Кнопка, с которой совпадают текущие ползунки, подсвечена. */
    static class PresetSetting extends SettingsTable.Setting{
        final boolean qualityRow;

        PresetSetting(String name, boolean qualityRow){
            super(name);
            this.qualityRow = qualityRow;
        }

        @Override
        public void add(SettingsTable table){
            table.row();
            table.table(row -> {
                row.left();
                addDesc(row.add(title).padRight(10f).minWidth(110f).left().get());
                if(qualityRow){
                    for(int i = 0; i < qualityLevels.length; i++){
                        preset(row, table, qualityNames[i], qualityKeys, qualityLevels[i]);
                    }
                }else{
                    preset(row, table, "sfx.preset.vivid", styleKeys, styleVivid);
                    preset(row, table, "sfx.preset.soft", styleKeys, styleSoft);
                }
            }).left().padTop(6f).row();
        }

        private static void preset(Table row, SettingsTable table, String key, String[] keys, int[] values){
            // у flatTogglet нет внутренних полей — длинное имя («Like the video» прежних версий) упиралось в рамку
            row.button(Core.bundle.get(key), Styles.flatTogglet, () -> {
                apply(keys, values);
                table.rebuild();
            }).checked(b -> matches(keys, values)).height(42f).minWidth(110f).pad(2f)
                .get().getLabelCell().padLeft(12f).padRight(12f);
        }
    }
}
