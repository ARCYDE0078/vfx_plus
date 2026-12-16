package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.Shader;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.game.EventType.BlockDestroyEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.world.Tile;
import mindustry.world.blocks.power.HeaterGenerator;
import mindustry.world.blocks.power.ImpactReactor;
import mindustry.world.blocks.power.NuclearReactor;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.VariableReactor;

/**
 * Взрывы реакторов вместо ванильных плоских кругов. Урон, звук и тряска — ванильные, меняется только картинка.
 *
 * Свой сценарий у каждого:
 *  - ториевый (и всё от NuclearReactor): бело-розовая вспышка, волна, огненный шар, гриб в высоту, фиолетовые разряды,
 *    долгое свечение заражённого пятна;
 *  - ударный: сначала схлопывание, потом белая сфера, двойная волна, кольцо плазмы, столб света и большой гриб;
 *  - эрекирский (VariableReactor): низкий огненный купол, брызги шлака по дугам — остывают на земле, рыжий дым;
 *  - неоплазменный: влажный выброс кусков, прожилки по земле, пульсирующие кляксы, споровое облако.
 *
 * Как заменяем ванильный эффект: BlockDestroyEvent приходит ДО onDestroyed() → createExplosion(), поэтому на этот
 * самый миг ставим блоку explodeEffect = Fx.none и возвращаем следующим кадром. Контент постоянно не меняется:
 * выключил мод или ползунок — ничего восстанавливать не надо. Модовые реакторы со своим эффектом не трогаем.
 *
 * Частицы не хранятся: положение каждой считается по возрасту взрыва и таблице случайных чисел — дёшево, на паузе
 * замирает само, и переполнять нечего. Хранится только список взрывов (до maxBlasts).
 *
 * Цепная реакция — ОДИН взрыв: реакторы рядом вливаются в него, центр и радиус берутся по всей накрытой площади.
 * Отдельные огни на местах реакторов — только там, куда общий шар не достаёт, и у тех, кто рванул заметно позже.
 *
 * Ударную волну и вспышку рисует итоговый шейдер (sfx-composite.frag): волна искажает сам мир, а не белое кольцо поверх.
 */
final class Blasts{
    static final int THORIUM = 0, IMPACT = 1, FLUX = 2, NEOPLASM = 3;
    static final int maxBlasts = 24, maxWaves = 4;
    /** Сколько реакторов цепочки помним поимённо (для огней на местах) и сколько огней показываем самое большее. */
    static final int maxMembers = 48, maxPops = 12;
    /**
     * Пока взрыв моложе growTicks, новые реакторы расширяют его самого; позже — только добавляют вспышку на своём месте,
     * иначе уже упавший шлак и трещины переехали бы вслед за центром. joinTicks — пауза, после которой это уже новый взрыв.
     */
    static final float growTicks = 20f, joinTicks = 120f, chainTicks = 420f;
    /** Реактор не дальше (радиус × link) от площади взрыва — та же цепочка. Больше maxRad общий взрыв не растёт. */
    static final float link = 1.2f, maxRad = 380f;
    /** Тиков живут следы на земле; всё, что в воздухе, заканчивается раньше airLife. */
    static final float life = 3600f, airLife = 640f;

    static final float zScorch = Layer.scorch + 0.6f;
    static final float zCrack = Layer.scorch + 0.8f;
    static final float zSplat = Layer.debris + 0.5f;
    static final float zDust = Sky.zLow + 0.2f;

    /** Цвета огня по «температуре» 1, 0.75, 0.5, 0.28, 0 (последний — уже дым). */
    static final float[][][] ramps = {
        {{1f, 0.95f, 1f}, {1f, 0.79f, 0.62f}, {1f, 0.43f, 0.22f}, {0.58f, 0.22f, 0.22f}, {0.46f, 0.42f, 0.45f}},
        {{1f, 0.99f, 0.94f}, {1f, 0.89f, 0.52f}, {1f, 0.58f, 0.18f}, {0.66f, 0.31f, 0.13f}, {0.49f, 0.43f, 0.37f}},
        {{1f, 0.93f, 0.62f}, {1f, 0.68f, 0.22f}, {0.95f, 0.38f, 0.07f}, {0.72f, 0.31f, 0.08f}, {0.48f, 0.39f, 0.31f}},
        {{0.99f, 0.74f, 0.44f}, {0.97f, 0.55f, 0.29f}, {0.86f, 0.30f, 0.21f}, {0.60f, 0.14f, 0.19f}, {0.40f, 0.19f, 0.18f}}};
    static final float[] knots = {1f, 0.75f, 0.5f, 0.28f, 0f};

    static final float[] rnd = new float[4096];
    static{
        Rand r = new Rand(7741);
        for(int i = 0; i < rnd.length; i++) rnd[i] = r.nextFloat();
    }

    static final class Blast{
        int type, seed;
        float x, y, rad, age, detail;
        /** Куда смещаются центр и радиус, пока цепочка подрывается. */
        float tx, ty, trad;
        /** Площадь, накрытая реакторами цепочки; base — самый крупный из их радиусов, thin — плотность частиц без учёта размера. */
        float minX, minY, maxX, maxY, base, thin, lastJoin;
        /** Насколько далеко от центра рвались реакторы, в том числе поздние: по этому отсекаем взрыв за кадром. */
        float span;
        /** Был хоть один ториевый — пятно после взрыва светится. */
        boolean radiation;
        /** Реакторы цепочки: где, какой радиус и на каком тике взрыва. */
        int members;
        final float[] mx = new float[maxMembers], my = new float[maxMembers], mr = new float[maxMembers], mt = new float[maxMembers];
        /** Цвет пола под реактором — для пыльной юбки. */
        float fr, fg, fb;
    }

    static final Seq<Blast> blasts = new Seq<>();
    static final ObjectMap<PowerGenerator, Effect> hidden = new ObjectMap<>();
    static final Rect view = new Rect();
    static final Color color = new Color(), floor = new Color();
    /** Показанная сейчас яркость вспышки экрана и цвет; цепная реакция не должна мигать (см. updateFlash). */
    static float flash, flashR, flashG, flashB, sinceFlash = 1000f;
    static final float[] waveX = new float[maxWaves], waveY = new float[maxWaves], waveR = new float[maxWaves],
        waveS = new float[maxWaves], waveW = new float[maxWaves];
    static int waveCount;
    static TextureRegion soft;
    static float amount = 1f;

    private Blasts(){}

    static void init(){
        Events.on(BlockDestroyEvent.class, e -> {
            try{
                destroyed(e.tile);
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] blasts", t);
            }
        });
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] blasts", t);
                clear();
            }
        });
    }

    static void clear(){
        blasts.clear();
        flash = 0f;
        sinceFlash = 1000f;
        waveCount = 0;
        restore();
    }

    // ==================== появление ====================

    static int type(PowerGenerator block){
        if(block instanceof NuclearReactor) return THORIUM;
        if(block instanceof ImpactReactor) return IMPACT;
        if(block instanceof VariableReactor) return FLUX;
        if(block instanceof HeaterGenerator && block.explosionDamage > 0) return NEOPLASM;
        return -1;
    }

    static void destroyed(Tile tile){
        float a = Puffs.amount(FxSettings.blasts);
        if(a <= 0f || tile == null || Vars.state.isMenu() || !Vars.state.rules.reactorExplosions) return;
        if(!(tile.build instanceof PowerGenerator.GeneratorBuild)) return;
        PowerGenerator.GeneratorBuild build = (PowerGenerator.GeneratorBuild)tile.build;
        PowerGenerator block = (PowerGenerator)build.block;
        int type = type(block);
        if(type < 0 || !build.shouldExplode() || build.inFogTo(Vars.player.team())) return;
        //в цепной реакции эффект блока может быть уже подменён в этом кадре — смотрим настоящий
        Effect own = hidden.get(block, block.explodeEffect);
        boolean vanilla = own == Fx.reactorExplosion || own == Fx.impactReactorExplosion
            || (block.minfo.mod == null && (type == FLUX || type == NEOPLASM));
        if(!vanilla && own != Fx.none) return;
        hide(block);

        float blockRad = Mathf.clamp(block.explosionRadius * Vars.tilesize, 64f, 220f);
        float rad = blockRad * (type == IMPACT ? 1.7f : type == NEOPLASM ? 1.25f : 1f);
        spawn(type, build.x, build.y, rad, tile);
    }

    static void hide(PowerGenerator block){
        if(block.explodeEffect == Fx.none) return;
        if(hidden.isEmpty()) Core.app.post(Blasts::restore);
        hidden.put(block, block.explodeEffect);
        block.explodeEffect = Fx.none;
    }

    static void restore(){
        for(ObjectMap.Entry<PowerGenerator, Effect> e : hidden.entries()) e.key.explodeEffect = e.value;
        hidden.clear();
    }

    static void spawn(int type, float x, float y, float rad, Tile tile){
        Blast near = null;
        float best = Float.MAX_VALUE;
        int young = 0;
        for(Blast o : blasts){
            if(o.age < airLife * 0.5f) young++;
            if(o.age - o.lastJoin > joinTicks || o.age > chainTicks) continue;
            float d = Mathf.len(Math.max(0f, Math.max(o.minX - x, x - o.maxX)), Math.max(0f, Math.max(o.minY - y, y - o.maxY)));
            //поздние реакторы площадь не расширяют, но цепочка могла уйти дальше по ним
            for(int i = 0; i < o.members; i++) d = Math.min(d, Mathf.dst(x, y, o.mx[i], o.my[i]));
            if(d <= Math.max(rad, o.base) * link && d < best){
                best = d;
                near = o;
            }
        }
        if(near != null){
            join(near, type, x, y, rad);
            return;
        }
        if(blasts.size >= maxBlasts) blasts.remove(0);
        Blast b = new Blast();
        b.type = type;
        b.x = b.tx = b.minX = b.maxX = x;
        b.y = b.ty = b.minY = b.maxY = y;
        b.rad = b.trad = b.base = rad;
        b.seed = Mathf.random(4095);
        b.thin = Mathf.clamp(Puffs.amount(FxSettings.blasts), 0.4f, 1.5f) / (1f + 0.3f * young);
        b.detail = b.thin;
        b.radiation = type == THORIUM;
        member(b, x, y, rad);
        Puffs.floorColor(tile.floor(), floor);
        b.fr = floor.r;
        b.fg = floor.g;
        b.fb = floor.b;
        blasts.add(b);
    }

    /** Ещё один реактор той же цепочки: общий взрыв растёт, а не появляется второй поверх. */
    static void join(Blast b, int type, float x, float y, float rad){
        b.lastJoin = b.age;
        if(type == THORIUM) b.radiation = true;
        member(b, x, y, rad);
        b.span = Math.max(b.span, Mathf.dst(x, y, b.tx, b.ty));
        if(b.age >= growTicks) return;
        //пока ничего не успело нарисоваться, вид взрыва можно сменить на более сильный
        if(b.age < 6f && rank(type) > rank(b.type)) b.type = type;
        b.minX = Math.min(b.minX, x);
        b.maxX = Math.max(b.maxX, x);
        b.minY = Math.min(b.minY, y);
        b.maxY = Math.max(b.maxY, y);
        b.base = Math.max(b.base, rad);
        b.tx = (b.minX + b.maxX) / 2f;
        b.ty = (b.minY + b.maxY) / 2f;
        float spread = Mathf.len(b.maxX - b.minX, b.maxY - b.minY) / 2f;
        b.span = Math.max(b.span, spread);
        float cap = Math.max(b.base, Math.min(maxRad, b.base * 1.75f));
        float byCount = b.base * (1f + 0.3f * (float)Math.log(b.members));
        b.trad = Mathf.clamp(Math.max(byCount, spread + b.base * 0.6f), b.base, cap);
        //крупному взрыву больше клубов и осколков, иначе он редкий
        b.detail = b.thin * Math.min(1.35f, Mathf.sqrt(b.trad / b.base));
    }

    static void member(Blast b, float x, float y, float rad){
        if(b.members >= maxMembers) return;
        int i = b.members++;
        b.mx[i] = x;
        b.my[i] = y;
        b.mr[i] = rad;
        b.mt[i] = b.age;
    }

    static int rank(int type){
        return type == IMPACT ? 3 : type == THORIUM ? 2 : type == FLUX ? 1 : 0;
    }

    static float rnd(Blast b, int i, int k){
        return rnd[(b.seed + i * 37 + k * 601) & 4095];
    }

    static int count(Blast b, int base){
        return Math.max(4, Math.round(base * b.detail));
    }

    // ==================== кадр ====================

    static void draw(){
        float dt = Vars.state.isPaused() ? 0f : Time.delta;
        if(!blasts.isEmpty()){
            float near = 1f - (float)Math.pow(0.75, dt);
            for(int i = 0; i < blasts.size; i++){
                Blast b = blasts.get(i);
                b.age += dt;
                //в первые тики под вспышкой ставим на место сразу, дальше — плавно
                float k = b.age < 4f ? 1f : near;
                b.x += (b.tx - b.x) * k;
                b.y += (b.ty - b.y) * k;
                b.rad += (b.trad - b.rad) * k;
            }
            blasts.removeAll(b -> b.age >= life);
        }
        amount = Puffs.amount(FxSettings.blasts);
        boolean show = amount > 0f && !Vars.state.isMenu();
        updateShock(show, dt);
        if(!show || blasts.isEmpty()) return;

        Sky.frame();
        soft = Puffs.soft();
        float z = Draw.z();
        Core.camera.bounds(view);
        for(Blast b : blasts){
            float reach = Math.max(b.rad * 2.4f, b.span + b.rad);
            if(b.x + reach < view.x || b.x - reach > view.x + view.width || b.y + reach < view.y || b.y - reach > view.y + view.height) continue;
            ground(b);
            if(b.age < airLife){
                air(b);
                pops(b);
            }
            if(b.radiation) radiation(b);
        }
        Draw.reset();
        Draw.z(z);
    }

    // ==================== волна и вспышка (для итогового шейдера) ====================

    static void updateShock(boolean show, float dt){
        waveCount = 0;
        float target = 0f, tr = 1f, tg = 1f, tb = 1f;
        if(show){
            for(int i = blasts.size - 1; i >= 0; i--){
                Blast b = blasts.get(i);
                float t = b.age;
                if(t > 90f) continue;
                float R = b.rad;
                //общий взрыв цепочки бьёт сильнее одиночного
                float big = Mathf.clamp(R / b.base - 1f);
                switch(b.type){
                    case THORIUM:
                        wave(b, t, 0f, 46f, R * 1.15f, 8f);
                        break;
                    case IMPACT:
                        if(t < 10f){
                            //схлопывание: кольцо идёт к центру и тянет картинку внутрь
                            float p = t / 10f;
                            addWave(b.x, b.y, R * 0.6f * (1f - p) + 4f, -6f * p, 14f);
                        }
                        wave(b, t, 10f, 42f, R * 1.25f, 10f);
                        wave(b, t, 20f, 60f, R * 0.85f, 5f);
                        break;
                    case FLUX:
                        wave(b, t, 0f, 40f, R, 5.5f);
                        break;
                    default:
                        wave(b, t, 0f, 36f, R * 1.05f, 4f);
                }

                float env;
                float cr = 1f, cg = 1f, cb = 1f;
                switch(b.type){
                    case THORIUM:
                        env = 0.6f * envelope(t, 0f, 20f);
                        cg = 0.86f;
                        cb = 0.95f;
                        break;
                    case IMPACT:
                        env = 0.6f * envelope(t, 10f, 28f);
                        cg = 0.97f;
                        cb = 0.86f;
                        break;
                    case FLUX:
                        env = 0.34f * envelope(t, 0f, 14f);
                        cg = 0.72f;
                        cb = 0.4f;
                        break;
                    default:
                        env = 0.2f * envelope(t, 0f, 16f);
                        cg = 0.45f;
                        cb = 0.34f;
                }
                if(env <= 0f) continue;
                //далеко за краем экрана вспышка слабее, чем прямо перед глазами
                Core.camera.bounds(view);
                float dx = Math.max(0f, Math.abs(b.x - Core.camera.position.x) - view.width / 2f);
                float dy = Math.max(0f, Math.abs(b.y - Core.camera.position.y) - view.height / 2f);
                env *= Mathf.clamp(1f - Mathf.len(dx, dy) / (R * 2f)) * Math.min(amount, 1.2f) * (1f + 0.25f * big);
                if(env > target){
                    target = env;
                    tr = cr;
                    tg = cg;
                    tb = cb;
                }
            }
        }
        sinceFlash += dt;
        if(target > flash + 0.05f && sinceFlash > 45f){
            flash = target;
            flashR = tr;
            flashG = tg;
            flashB = tb;
            sinceFlash = 0f;
        }else{
            //только затухание: новые взрывы подряд поддерживают яркость, но не «щёлкают» ею заново
            flash = Math.max(Math.min(target, flash), flash - 0.05f * dt);
        }
        if(!show) flash = 0f;
    }

    static float envelope(float t, float start, float dur){
        float p = (t - start) / dur;
        if(p < 0f || p >= 1f) return 0f;
        return (1f - p) * (1f - p);
    }

    static void wave(Blast b, float t, float start, float dur, float maxR, float strength){
        float p = (t - start) / dur;
        if(p <= 0f || p >= 1f) return;
        float q = 1f - p;
        float r = maxR * (1f - q * q * Mathf.sqrt(q));
        strength *= 1f + 0.35f * Mathf.clamp(b.rad / b.base - 1f);
        addWave(b.x, b.y, r, strength * q * Mathf.clamp(p * 8f) * Math.min(amount, 1.5f), 9f + maxR * 0.09f * p);
    }

    static void addWave(float x, float y, float r, float strength, float width){
        if(waveCount >= maxWaves || strength == 0f) return;
        int i = waveCount++;
        waveX[i] = x;
        waveY[i] = y;
        waveR[i] = r;
        waveS[i] = strength;
        waveW[i] = width;
    }

    private static final String[] waveNames = {"u_wave0", "u_wave1", "u_wave2", "u_wave3"};

    /** Зовёт PostFx перед итоговым проходом. Ставить нужно всегда, и нули тоже: униформы переживают кадр. */
    static void uniforms(Shader s){
        float cw = Math.max(Core.camera.width, 1f), ch = Math.max(Core.camera.height, 1f);
        float left = Core.camera.position.x - cw / 2f, bottom = Core.camera.position.y - ch / 2f;
        for(int i = 0; i < maxWaves; i++){
            if(i < waveCount){
                s.setUniformf(waveNames[i], (waveX[i] - left) / cw, (waveY[i] - bottom) / ch, waveR[i] / ch, waveS[i] / ch);
            }else{
                s.setUniformf(waveNames[i], 0f, 0f, 0f, 0f);
            }
        }
        s.setUniformf("u_waveW", width(0, ch), width(1, ch), width(2, ch), width(3, ch));
        s.setUniformf("u_flash", flashR, flashG, flashB, flash);
    }

    static float width(int i, float ch){
        return i < waveCount ? waveW[i] / ch : 1f;
    }

    /** Свет взрывов: зовёт Lights, когда собирает вспышки кадра (ванильного эффекта, по которому он светил бы, нет). */
    static void lights(){
        if(amount <= 0f) return;
        for(Blast b : blasts){
            float t = b.age;
            if(t < airLife){
                int shown = 0;
                for(int i = 0; i < b.members && shown < maxPops; i++){
                    if(!popped(b, i)) continue;
                    shown++;
                    float pt = t - popStart(b, i);
                    if(pt < 0f || pt >= 40f) continue;
                    float[] c = ramps[b.type][1];
                    color.set(c[0], c[1], c[2], 1f);
                    Lights.addFlash(b.mx[i], b.my[i], Math.min(180f, b.mr[i] * 0.8f), 1f - pt / 40f, color);
                }
            }
            if(t >= 220f) continue;
            float[] c = ramps[b.type][t < 8f ? 0 : t < 60f ? 1 : 2];
            float start = b.type == IMPACT ? 10f : 0f;
            float hot = t < start ? 0.2f : Math.max(1f - (t - start) / 60f, 0.55f * (1f - (t - start) / 210f));
            if(hot <= 0.05f) continue;
            color.set(c[0], c[1], c[2], 1f);
            Lights.addFlash(b.x, b.y, Math.min(330f, b.rad * (t < 30f ? 1.35f : 0.9f)), Math.min(1f, hot), color);
        }
    }

    // ==================== огни на местах реакторов ====================

    /** Свой огонь — у реактора далеко от центра общего взрыва и у рванувшего заметно позже. Соседние сливаются в один. */
    static boolean popped(Blast b, int i){
        if(!own(b, i)) return false;
        for(int j = 0; j < i; j++){
            if(own(b, j) && Math.abs(b.mt[j] - b.mt[i]) < 20f && Mathf.within(b.mx[i], b.my[i], b.mx[j], b.my[j], b.mr[i] * 0.4f)) return false;
        }
        return true;
    }

    static boolean own(Blast b, int i){
        return b.mt[i] >= growTicks || !Mathf.within(b.mx[i], b.my[i], b.tx, b.ty, b.trad * 0.5f);
    }

    /** Чуть вразнобой и не раньше пятого тика — к этому времени место общего взрыва уже известно. */
    static float popStart(Blast b, int i){
        return Math.max(5f, b.mt[i] + 7f * rnd(b, i, 76));
    }

    static void pops(Blast b){
        int shown = 0;
        float[] mid = ramps[b.type][1];
        for(int i = 0; i < b.members && shown < maxPops; i++){
            if(!popped(b, i)) continue;
            shown++;
            float t = b.age - popStart(b, i);
            if(t < 0f || t >= 60f) continue;
            float x = b.mx[i], y = b.my[i], R = b.mr[i] * 0.55f;
            float grow = 1f - Mathf.pow(1f - Mathf.clamp(t / 9f), 3f);
            float fade = 1f - t / 60f;
            glow(x, y, R * 0.9f * (0.4f + 0.6f * grow), mid[0], mid[1], mid[2], 0.65f * fade * fade, Sky.zGlowLow);
            if(t < 14f) glow(x, y, R * 0.55f * grow, 1f, 0.95f, 0.9f, 0.75f * (1f - t / 14f), Sky.zGlowHigh);
            int n = count(b, 10);
            for(int k = 0; k < n; k++){
                int id = 200 + i * 19 + k;
                float a = rnd(b, id, 28) * 360f, u = Mathf.sqrt(rnd(b, id, 29));
                float d = R * 0.5f * u * grow;
                float h = R * 0.3f * (1f - u * u) * grow + t * 0.3f * rnd(b, id, 30);
                float temp = 1.05f - t / (30f + 26f * rnd(b, id, 31)) - u * 0.14f;
                float alpha = Mathf.clamp(t / 2f) * Mathf.clamp((60f - t) / 28f) * (0.45f + 0.55f * Mathf.clamp(temp / 0.45f));
                shade = (rnd(b, id, 73) - 0.4f) * 1.4f;
                puff(b, x + Mathf.cosDeg(a) * d, y + Mathf.sinDeg(a) * d, h, R * (0.16f + 0.12f * rnd(b, id, 32)) * (0.5f + 0.5f * grow), temp, alpha, id);
            }
            ring(x, y, t, 0f, 22f, R * 1.35f, mid[0], mid[1], mid[2]);
        }
    }

    // ==================== земля ====================

    static void ground(Blast b){
        float t = b.age, R = b.rad;
        float start = b.type == IMPACT ? 10f : 0f;
        if(t < start) return;
        float tt = t - start;
        float fade = Mathf.clamp((life - t) / 900f);
        float in = Mathf.clamp(tt / 7f);
        boolean organic = b.type == NEOPLASM;

        //гарь: тёмное пятно, комья и лучи выжженной земли
        Draw.z(zScorch);
        float dr = organic ? 0.14f : 0.02f, dg = organic ? 0.03f : 0.015f, db = organic ? 0.035f : 0.02f;
        Draw.color(dr, dg, db, 0.46f * fade * in);
        Draw.rect(soft, b.x, b.y, R * 0.9f, R * 0.9f);
        for(int i = 0; i < 11; i++){
            float a = rnd(b, i, 1) * 360f, d = R * 0.22f * Mathf.sqrt(rnd(b, i, 2));
            float s = R * (0.1f + 0.14f * rnd(b, i, 3));
            Draw.color(dr, dg, db, 0.38f * fade * in);
            Draw.rect(FireSmoke.tex((int)(rnd(b, i, 4) * 3.99f)), b.x + Mathf.cosDeg(a) * d, b.y + Mathf.sinDeg(a) * d, s * 2f, s * 2f, rnd(b, i, 5) * 360f);
        }
        //копоть на местах реакторов, чтобы вытянутая ферма выгорела по своей форме, а не кругом
        for(int i = 0; i < b.members; i++){
            if(Mathf.within(b.mx[i], b.my[i], b.x, b.y, R * 0.2f)) continue;
            Draw.color(dr, dg, db, 0.34f * fade * Mathf.clamp((t - b.mt[i]) / 7f));
            Draw.rect(soft, b.mx[i], b.my[i], b.mr[i] * 0.5f, b.mr[i] * 0.5f);
        }
        if(!organic){
            float grow = 1f - Mathf.pow(1f - Mathf.clamp(tt / 16f), 3f);
            Draw.color(dr, dg, db, 0.5f * fade);
            for(int i = 0; i < 22; i++){
                float a = (i + rnd(b, i, 6)) * 360f / 22f;
                float from = R * 0.1f, len = R * (0.22f + 0.38f * rnd(b, i, 7)) * grow;
                Drawf.tri(b.x + Mathf.cosDeg(a) * from, b.y + Mathf.sinDeg(a) * from, 3f + 6f * rnd(b, i, 8), len, a);
            }
        }

        //раскалённые трещины остывают
        if(b.type != NEOPLASM && tt < 1500f){
            float heat = Mathf.clamp(1f - (tt - 30f) / 1470f);
            Draw.z(zCrack);
            Draw.blend(Blending.additive);
            Draw.color(1f, 0.25f + 0.42f * heat, 0.08f + 0.12f * heat * heat, 0.85f * heat * in);
            for(int i = 0; i < 9; i++){
                float a = (i + rnd(b, i, 9) * 0.7f) * 40f;
                float px = b.x, py = b.y;
                for(int s = 0; s < 4; s++){
                    float na = a + (rnd(b, i * 5 + s, 10) - 0.5f) * 80f;
                    float len = R * 0.085f * (0.6f + rnd(b, i * 5 + s, 11));
                    float nx = px + Mathf.cosDeg(na) * len, ny = py + Mathf.sinDeg(na) * len;
                    Lines.stroke((2.4f - s * 0.5f) * (0.5f + 0.5f * heat));
                    Lines.line(px, py, nx, ny);
                    px = nx;
                    py = ny;
                }
            }
            Draw.color(1f, 0.45f, 0.12f, 0.45f * heat * heat * in);
            Draw.rect(soft, b.x, b.y, R * 0.5f, R * 0.5f);
            Draw.blend();
            if(heat > 0.1f) Drawf.light(b.x, b.y, R * 0.5f * heat + 16f, color.set(1f, 0.55f, 0.2f, 1f), 0.6f * heat);
        }

        if(b.type == FLUX) splats(b, tt, fade);
        if(b.type == NEOPLASM){
            veins(b, tt, fade);
            organicSplats(b, tt, fade);
        }
    }

    /** Время полёта, положение и высота куска, брошенного под углом: результат в fx, fy, fh. */
    static float fx, fy, fh;

    static float flight(Blast b, int i, float minV, float maxV, float minUp, float maxUp, float tau, float g){
        float a = rnd(b, i, 12) * 360f;
        float scale = b.rad / 150f;
        float v = (minV + (maxV - minV) * rnd(b, i, 13)) * scale;
        float up = (minUp + (maxUp - minUp) * rnd(b, i, 14)) * Mathf.sqrt(scale);
        float total = 2f * up / g;
        float s = Math.min(tau, total);
        //воздух притормаживает: дальность растёт всё медленнее
        float dist = v * s * (1f - 0.22f * s / total);
        fx = b.x + Mathf.cosDeg(a) * dist;
        fy = b.y + Mathf.sinDeg(a) * dist;
        fh = Math.max(0f, up * s - g * s * s / 2f);
        return total;
    }

    static void splats(Blast b, float t, float fade){
        float alpha = fade * Mathf.clamp((1600f - t) / 500f);
        if(alpha <= 0.01f) return;
        int n = count(b, 44);
        for(int i = 0; i < n; i++){
            float total = flight(b, i, 0.7f, 2.7f, 1.6f, 4.2f, t, 0.11f);
            float since = t - total;
            if(since < 0f) continue;
            float cool = Mathf.clamp(since / 230f);
            float heat = 1f - cool;
            float size = (1.2f + 2f * rnd(b, i, 15)) * (1f + 0.35f * Mathf.clamp(since / 8f));
            if(heat > 0.02f) glow(fx, fy, size * 3.4f, 1f, 0.42f, 0.06f, 0.45f * heat * heat * alpha, zSplat - 0.05f);
            Draw.z(zSplat);
            //клякса вытянута по направлению полёта и остывает в тёмную корку
            float a = rnd(b, i, 12) * 360f, rot = rnd(b, i, 16) * 360f;
            float cx = Mathf.cosDeg(a) * size, cy = Mathf.sinDeg(a) * size;
            Draw.color(Mathf.lerp(1f, 0.19f, cool), Mathf.lerp(0.58f, 0.1f, Mathf.sqrt(cool)), Mathf.lerp(0.12f, 0.09f, cool), alpha * (0.95f - 0.3f * cool));
            Fill.poly(fx, fy, 7, size, rot);
            Fill.poly(fx + cx * 0.85f, fy + cy * 0.85f, 6, size * 0.6f, rot * 2f);
            Fill.circle(fx + cx * 1.9f, fy + cy * 1.9f, size * 0.26f);
            if(heat > 0.4f){
                Draw.color(1f, 0.87f, 0.4f, alpha * (heat - 0.4f) / 0.6f);
                Fill.poly(fx, fy, 6, size * 0.5f, rot);
            }
        }
    }

    static void veins(Blast b, float t, float fade){
        float alpha = fade * Mathf.clamp((1800f - t) / 600f);
        if(alpha <= 0.01f) return;
        float R = b.rad;
        float grow = 1f - Mathf.pow(1f - Mathf.clamp(t / 70f), 2f);
        Draw.z(zCrack);
        for(int i = 0; i < 11; i++){
            float a = (i + rnd(b, i, 19) * 0.8f) * 360f / 11f;
            float total = R * (0.42f + 0.38f * rnd(b, i, 20)) * grow;
            float px = b.x, py = b.y, done = 0f;
            float seg = R * 0.085f;
            for(int s = 0; s < 10 && done < total; s++){
                float na = a + (rnd(b, i * 11 + s, 21) - 0.5f) * 90f;
                float len = Math.min(seg, total - done);
                float nx = px + Mathf.cosDeg(na) * len, ny = py + Mathf.sinDeg(na) * len;
                float taper = 1f - done / (R * 0.82f);
                float pulse = 0.5f + 0.5f * Mathf.sin(t / 8f - done / 9f);
                Draw.color(0.32f, 0.03f, 0.07f, alpha);
                Lines.stroke(1f + 3.6f * taper + pulse * 0.8f);
                Lines.line(px, py, nx, ny);
                Draw.color(0.9f, 0.36f, 0.24f, alpha * (0.45f + 0.5f * pulse) * Mathf.clamp((900f - t) / 400f + 0.25f));
                Lines.stroke(0.3f + 1.2f * taper);
                Lines.line(px, py, nx, ny);
                //отросток в сторону
                if(s > 1 && rnd(b, i * 11 + s, 22) < 0.35f){
                    float ba = na + (rnd(b, i * 11 + s, 23) < 0.5f ? 62f : -62f);
                    float bl = seg * (0.6f + rnd(b, i * 11 + s, 24));
                    Draw.color(0.36f, 0.04f, 0.08f, alpha * 0.9f);
                    Lines.stroke(0.6f + 1.5f * taper);
                    Lines.line(nx, ny, nx + Mathf.cosDeg(ba) * bl, ny + Mathf.sinDeg(ba) * bl);
                }
                px = nx;
                py = ny;
                done += len;
            }
        }
    }

    /** Комок неоплазмы: тёмный край, мясистая середина, влажный блик. */
    static void goo(float x, float y, float r, float alpha){
        Draw.color(0.34f, 0.04f, 0.09f, alpha);
        Fill.circle(x, y, r);
        Draw.color(0.86f, 0.29f, 0.21f, alpha);
        Fill.circle(x + r * 0.06f, y + r * 0.1f, r * 0.68f);
        Draw.color(1f, 0.66f, 0.42f, alpha * 0.9f);
        Fill.circle(x + r * 0.24f, y + r * 0.32f, r * 0.22f);
    }

    static void organicSplats(Blast b, float t, float fade){
        float alpha = fade * Mathf.clamp((1900f - t) / 600f);
        if(alpha <= 0.01f) return;
        int n = count(b, 30);
        float still = Mathf.clamp(1f - (t - 500f) / 500f);
        Draw.z(zSplat);
        for(int i = 0; i < n; i++){
            float total = flight(b, i, 0.5f, 2.2f, 1.4f, 3.6f, t, 0.11f);
            if(t < total) continue;
            float pulse = 1f + 0.16f * still * Mathf.sin((t + rnd(b, i, 25) * 60f) / 9f);
            float size = (2.6f + 4f * rnd(b, i, 15)) * pulse;
            float rot = rnd(b, i, 16) * 360f;
            for(int k = 0; k < 2; k++){
                float a = rot + k * 170f;
                goo(fx + Mathf.cosDeg(a) * size * 0.9f, fy + Mathf.sinDeg(a) * size * 0.9f, size * (0.32f + 0.22f * rnd(b, i * 2 + k, 18)), alpha);
            }
            goo(fx, fy, size, alpha);
        }
    }

    // ==================== воздух ====================

    static void air(Blast b){
        float t = b.age, R = b.rad;
        //большой огненный шар цепочки догорает дольше одиночного, иначе он кажется лёгким
        float slow = 1f + 0.6f * Mathf.clamp(R / b.base - 1f);
        switch(b.type){
            case THORIUM:
                fireball(b, t / slow, R);
                skirt(b, t, R);
                mushroom(b, t, R, cloudHeight(b, 0.8f), cloudWidth(b, 0.33f));
                arcs(b, t, R);
                ring(b.x, b.y, t, 0f, 46f, R * 1.15f, 1f, 0.82f, 0.95f);
                chunks(b, t, count(b, 20));
                break;
            case IMPACT:
                if(t < 10f){
                    implosion(b, t, R);
                    return;
                }
                t -= 10f;
                sphere(b, t, R);
                pillar(b, t, R);
                skirt(b, t, R);
                mushroom(b, t, R, cloudHeight(b, 0.9f), cloudWidth(b, 0.36f));
                plasmaRing(b, t, R);
                ring(b.x, b.y, t, 10f, 60f, R * 0.85f, 1f, 0.66f, 0.3f);
                chunks(b, t, count(b, 24));
                ring(b.x, b.y, t, 0f, 42f, R * 1.25f, 1f, 0.93f, 0.66f);
                break;
            case FLUX:
                fireball(b, t / slow, R * 0.95f);
                dome(b, t, R);
                jets(b, t, R);
                droplets(b, t, count(b, 56));
                smokePlume(b, t, R);
                ring(b.x, b.y, t, 0f, 40f, R, 1f, 0.74f, 0.35f);
                break;
            default:
                burst(b, t, R);
                blobs(b, t, count(b, 30));
                dome(b, t, R * 0.8f);
                smokePlume(b, t, R * 0.85f);
                ring(b.x, b.y, t, 0f, 36f, R * 1.05f, 0.95f, 0.36f, 0.3f);
        }
    }

    /**
     * Высота гриба. У общего взрыва цепочки растёт медленнее радиуса и не выше половины камеры: выше клубы «улетают
     * за объектив» и гаснут (см. puff).
     */
    static float cloudHeight(Blast b, float k){
        float single = b.base * k;
        return single + Math.min((b.rad - b.base) * 0.25f, Math.max(0f, Sky.camH * 0.5f - single));
    }

    static float cloudWidth(Blast b, float k){
        return b.base * k + (b.rad - b.base) * 0.22f;
    }

    /** Цвет по температуре 0…1 в color. */
    static void heatColor(int type, float temp, float alpha){
        float[][] ramp = ramps[type];
        temp = Mathf.clamp(temp);
        int i = 0;
        while(i < knots.length - 2 && temp < knots[i + 1]) i++;
        float f = Mathf.clamp((temp - knots[i + 1]) / (knots[i] - knots[i + 1]));
        float[] hi = ramp[i], lo = ramp[i + 1];
        color.set(Mathf.lerp(lo[0], hi[0], f), Mathf.lerp(lo[1], hi[1], f), Mathf.lerp(lo[2], hi[2], f), alpha);
    }

    /**
     * Клуб огня-дыма в высоте. h добавляет и перспективу (Sky), и сдвиг вверх по экрану — без него гриб над центром
     * экрана был бы виден ровно сверху и читался кругом. Горячий рисуется внутри захвата свечения, остывший — над авиацией.
     */
    /** Освещённость следующего клуба: −1 снизу, 1 сверху. Видна только на остывшем дыме. */
    static float shade;

    static void puff(Blast b, float x, float y, float h, float r, float temp, float alpha, int i){
        if(alpha <= 0.01f) return;
        float s = Sky.project(x + h * 0.16f, y + h * 0.7f, h);
        float sx = Sky.px, sy = Sky.py;
        float rad = r * s;
        alpha *= Mathf.clamp((Sky.kMax - Sky.depth(h)) * 6f);
        heatColor(b.type, temp, alpha);
        if(temp < 0.5f){
            float k = 1f + shade * 0.34f * Mathf.clamp((0.5f - temp) / 0.3f);
            color.r = Math.min(1f, color.r * k);
            color.g = Math.min(1f, color.g * k);
            color.b = Math.min(1f, color.b * k);
        }
        boolean hot = temp > 0.38f;
        Draw.z((hot ? Sky.zGlowLow : Sky.zHigh) + Math.min(h, 300f) * 0.0008f);
        Draw.color(color);
        Draw.rect(FireSmoke.tex(i & 3), sx, sy, rad * 2.2f, rad * 2.2f, rnd(b, i, 26) * 60f - 30f + b.age * (rnd(b, i, 27) - 0.5f) * 0.3f);
        if(temp > 0.55f){
            float g = (temp - 0.55f) / 0.45f;
            Draw.blend(Blending.additive);
            Draw.color(color.r, color.g, color.b, alpha * g * 0.38f);
            Draw.rect(soft, sx, sy, rad * 2.9f, rad * 2.9f);
            Draw.blend();
        }
    }

    static void glow(float x, float y, float r, float cr, float cg, float cb, float a, float z){
        if(a <= 0.004f || r <= 0f) return;
        Draw.z(z);
        Draw.blend(Blending.additive);
        Draw.color(cr, cg, cb, Math.min(a, 1f));
        Draw.rect(soft, x, y, r * 2f, r * 2f);
        Draw.blend();
    }

    static void fireball(Blast b, float t, float R){
        if(t >= 70f) return;
        float[] mid = ramps[b.type][1];
        float grow = 1f - Mathf.pow(1f - Mathf.clamp(t / 12f), 3f);
        float fade = 1f - Mathf.clamp((t - 8f) / 62f);
        glow(b.x, b.y, R * 0.75f * (0.4f + 0.6f * grow), mid[0], mid[1], mid[2], 0.9f * fade * fade, Sky.zGlowLow);
        glow(b.x, b.y, R * 0.32f * grow, 1f, 0.97f, 0.93f, fade * fade, Sky.zGlowLow + 0.02f);
        if(t < 26f) glow(b.x, b.y, R * 0.55f * grow, 1f, 0.95f, 0.9f, 0.7f * (1f - t / 26f), Sky.zGlowHigh);

        //комья огня, разлетающиеся из центра
        int n = count(b, 34);
        for(int i = 0; i < n; i++){
            float a = rnd(b, i, 28) * 360f, u = Mathf.sqrt(rnd(b, i, 29));
            float d = R * 0.34f * u * (1f - Mathf.pow(1f - Mathf.clamp(t / 34f), 3f));
            float h = R * 0.16f * (1f - u * u) * grow + t * 0.25f * rnd(b, i, 30);
            float temp = 1.05f - t / ((38f + 34f * rnd(b, i, 31)) * (b.type == FLUX ? 1.5f : 1f)) - u * 0.14f;
            float alpha = Mathf.clamp(t / 2f) * Mathf.clamp((70f - t) / 30f) * (0.45f + 0.55f * Mathf.clamp(temp / 0.45f));
            shade = (rnd(b, i, 73) - 0.4f) * 1.4f;
            puff(b, b.x + Mathf.cosDeg(a) * d, b.y + Mathf.sinDeg(a) * d, h, R * (0.07f + 0.06f * rnd(b, i, 32)) * (0.5f + 0.5f * grow), temp, alpha, i);
        }
    }

    /** Гриб: ножка с потоком вверх и шляпка, клубы в которой закатываются наружу и под низ. */
    static void mushroom(Blast b, float t, float R, float H, float capR){
        if(t < 6f) return;
        float q = 1f - (float)Math.exp(-(t - 6f) / 62f);
        float hc = H * q + Math.max(0f, t - 120f) * 0.05f;
        float rc = capR * (0.34f + 0.66f * q) * (1f + Math.max(0f, t - 150f) / 760f);
        float out = Mathf.clamp((airLife - 20f - t) / 260f);
        float in = Mathf.clamp((t - 6f) / 8f);

        //ножка
        int stem = count(b, 30);
        for(int i = 0; i < stem; i++){
            float frac = Mathf.mod((i + rnd(b, i, 33)) / stem + t * 0.0042f, 1f);
            float a = rnd(b, i, 34) * 360f, d = capR * 0.14f * rnd(b, i, 35) * (1.5f - Mathf.sin(frac * Mathf.PI));
            float r = capR * (0.16f + 0.1f * rnd(b, i, 36)) * (1.35f - 0.55f * Mathf.sin(frac * Mathf.PI)) * (0.6f + 0.4f * q);
            float temp = 0.98f - t / (105f + 40f * rnd(b, i, 37)) + (1f - frac) * 0.12f;
            float alpha = 0.9f * in * out * Mathf.clamp(frac * 7f) * Mathf.clamp((300f - t) / 130f);
            shade = (rnd(b, i, 73) - 0.5f) * 1.2f;
            puff(b, b.x + Mathf.cosDeg(a) * d, b.y + Mathf.sinDeg(a) * d, hc * frac, r, temp, alpha, i + 40);
        }

        //шляпка
        int cap = count(b, 66);
        for(int i = 0; i < cap; i++){
            float theta = rnd(b, i, 38) * 360f;
            float u = 0.45f + 0.55f * Mathf.sqrt(rnd(b, i, 39));
            //фаза «перекатывания»: сначала быстро, потом всё ленивее
            float phi = rnd(b, i, 40) * 360f - 150f * q - t * 0.25f;
            float radial = rc * u * (0.62f + 0.38f * Mathf.cosDeg(phi));
            float vert = rc * 0.34f * u * Mathf.sinDeg(phi);
            float x = b.x + Mathf.cosDeg(theta) * radial;
            float y = b.y + Mathf.sinDeg(theta) * radial * 0.58f;
            float under = Math.max(0f, -Mathf.sinDeg(phi));
            float temp = 1.08f - t / (78f + 62f * rnd(b, i, 41)) + under * 0.2f * Mathf.clamp((230f - t) / 120f) - (u - 0.7f) * 0.2f;
            float r = rc * (0.27f + 0.15f * rnd(b, i, 42)) * (1f + 0.25f * Mathf.clamp((t - 200f) / 400f));
            //каждый клуб тает в свой срок: облако редеет клочьями, а не гаснет целиком
            float left = Mathf.clamp((190f + 340f * rnd(b, i, 72) - t) / 110f);
            //свет сверху-справа, как у ванильных теней
            shade = u * (Mathf.sinDeg(phi) * 0.9f + (Mathf.cosDeg(theta) + Mathf.sinDeg(theta)) * 0.35f);
            puff(b, x, y, Math.max(0f, hc + vert), r * (1f + 0.3f * (1f - left)), temp, in * out * left, i);
        }

        //жар под шляпкой
        float hot = Mathf.clamp(1f - t / 130f);
        if(hot > 0f){
            float[] c = ramps[b.type][2];
            float s = Sky.project(b.x + hc * 0.16f, b.y + (hc - rc * 0.2f) * 0.7f, hc);
            glow(Sky.px, Sky.py, rc * 1.15f * s, c[0], c[1], c[2], 0.55f * hot * in, Sky.zGlowLow + 0.3f);
        }
        float s = Sky.project(b.x + hc * 0.16f, b.y + hc * 0.7f, hc);
        Reflections.noReflect(Sky.px, Sky.py, rc * 1.5f * s, out);
    }

    /** Юбка пыли по земле за волной, цветом пола. */
    static void skirt(Blast b, float t, float R){
        if(t >= 210f) return;
        int n = count(b, 38);
        float spread = 1f - (float)Math.exp(-t / 24f);
        float alpha = 0.5f * Mathf.clamp(t / 6f) * Mathf.clamp((210f - t) / 130f);
        Draw.z(zDust);
        for(int i = 0; i < n; i++){
            float a = (i + rnd(b, i, 43)) * 360f / n;
            float d = R * (0.55f + 0.34f * rnd(b, i, 44)) * spread + t * 0.04f;
            float r = R * 0.055f + R * 0.075f * spread * rnd(b, i, 45) + t * 0.025f;
            float tone = 0.75f + 0.5f * rnd(b, i, 46);
            Draw.color(Math.min(1f, b.fr * tone + 0.12f), Math.min(1f, b.fg * tone + 0.11f), Math.min(1f, b.fb * tone + 0.1f), alpha);
            Draw.rect(FireSmoke.tex(i & 3), b.x + Mathf.cosDeg(a) * d, b.y + Mathf.sinDeg(a) * d, r * 2.2f, r * 2.2f, rnd(b, i, 47) * 40f - 20f);
        }
    }

    /** Тонкий светящийся гребень волны — виден и без пост-обработки. */
    static void ring(float x, float y, float t, float start, float dur, float maxR, float cr, float cg, float cb){
        float p = (t - start) / dur;
        if(p <= 0f || p >= 1f) return;
        float q = 1f - p;
        float r = maxR * (1f - q * q * Mathf.sqrt(q));
        Draw.z(Sky.zGlowLow + 0.4f);
        Draw.blend(Blending.additive);
        Draw.color(cr, cg, cb, 0.55f * q * q);
        Lines.stroke(1f + 5f * q);
        Lines.circle(x, y, r);
        Draw.color(cr, cg, cb, 0.18f * q);
        Lines.stroke(5f + 12f * q);
        Lines.circle(x, y, r * 0.96f);
        Draw.blend();
    }

    static void chunks(Blast b, float t, int n){
        if(t >= 420f) return;
        float out = Mathf.clamp((420f - t) / 120f);
        for(int i = 0; i < n; i++){
            float total = flight(b, i, 0.9f, 3.2f, 1.8f, 4.6f, t, 0.1f);
            boolean flying = t < total;
            float heat = Mathf.clamp(1f - t / 230f);
            float size = 1.3f + 2.2f * rnd(b, i, 48);

            //дымный хвост по пройденному пути; после падения догоняет кусок и тает
            for(int k = 6; k >= 1; k--){
                float tau = Math.min(t, total) - k * 2.6f;
                float age = t - tau;
                if(tau <= 0f || age > 40f) continue;
                flight(b, i, 0.9f, 3.2f, 1.8f, 4.6f, tau, 0.1f);
                float s = Sky.project(fx + fh * 0.1f, fy + fh * 0.55f, fh);
                Draw.z(fh < Sky.lowH ? Sky.zLow : Sky.zHigh);
                Draw.color(0.22f, 0.2f, 0.19f, 0.55f * (1f - age / 40f));
                Draw.rect(soft, Sky.px, Sky.py, (size + age * 0.16f) * 2.4f * s, (size + age * 0.16f) * 2.4f * s);
            }

            flight(b, i, 0.9f, 3.2f, 1.8f, 4.6f, t, 0.1f);
            if(flying){
                //тень на земле показывает высоту
                Draw.z(Layer.flyingUnitLow - 1f);
                Draw.color(0f, 0f, 0f, 0.28f);
                Fill.circle(fx - 2f - fh * 0.1f, fy - 2f - fh * 0.1f, size * 0.8f);
            }
            float s = Sky.project(fx + fh * 0.1f, fy + fh * 0.55f, fh);
            float sx = Sky.px, sy = Sky.py;
            Draw.z(flying ? Sky.zHigh + 0.1f : zSplat);
            Draw.color(0.13f, 0.11f, 0.11f, out);
            Fill.poly(sx, sy, 3 + (i & 1), size * s, flying ? t * (6f + 10f * rnd(b, i, 49)) : rnd(b, i, 49) * 360f);
            if(heat > 0f){
                float[] c = ramps[b.type][2];
                glow(sx, sy, size * 2.6f * s, c[0], c[1], c[2], heat * out, flying ? Sky.zGlowLow + 0.35f : zSplat + 0.1f);
            }
        }
    }

    /** Разряды из центра ториевого взрыва. */
    static void arcs(Blast b, float t, float R){
        if(t >= 52f) return;
        float fade = 1f - t / 52f;
        int step = (int)(t / 3.5f);
        Draw.z(Sky.zGlowLow + 0.45f);
        Draw.blend(Blending.additive);
        for(int i = 0; i < 7; i++){
            int k = i * 17 + step * 29;
            if(rnd(b, k, 50) < 0.3f) continue;
            float a = rnd(b, k, 51) * 360f, len = R * (0.22f + 0.4f * rnd(b, k, 52));
            float px = b.x, py = b.y;
            for(int s = 1; s <= 6; s++){
                float f = s / 6f;
                float off = (rnd(b, k + s, 53) - 0.5f) * len * 0.3f * (1f - f * 0.5f);
                float nx = b.x + Mathf.cosDeg(a) * len * f - Mathf.sinDeg(a) * off;
                float ny = b.y + Mathf.sinDeg(a) * len * f + Mathf.cosDeg(a) * off;
                Draw.color(0.68f, 0.45f, 0.98f, 0.75f * fade);
                Lines.stroke(3.4f * (1f - f * 0.6f));
                Lines.line(px, py, nx, ny);
                Draw.color(1f, 0.94f, 1f, fade);
                Lines.stroke(1.1f * (1f - f * 0.5f));
                Lines.line(px, py, nx, ny);
                px = nx;
                py = ny;
            }
        }
        Draw.blend();
    }

    /** Фиолетовое свечение пятна и редкие светлячки над ним — долго после взрыва. */
    static void radiation(Blast b){
        float t = b.age;
        if(t < 40f || t >= 1600f) return;
        float R = b.rad;
        float fade = Mathf.clamp((t - 40f) / 120f) * Mathf.clamp((1600f - t) / 700f);
        float pulse = 0.82f + 0.18f * Mathf.sin(t / 17f);
        glow(b.x, b.y, R * 0.42f * pulse, 0.66f, 0.42f, 0.95f, 0.3f * fade * pulse, Sky.zGlowLow - 0.1f);
        glow(b.x, b.y, R * 0.18f, 0.98f, 0.62f, 0.82f, 0.3f * fade, Sky.zGlowLow - 0.08f);
        Drawf.light(b.x, b.y, R * 0.55f, color.set(0.7f, 0.45f, 1f, 1f), 0.5f * fade);
        int n = count(b, 18);
        for(int i = 0; i < n; i++){
            float frac = Mathf.mod(rnd(b, i, 54) + t * (0.004f + 0.004f * rnd(b, i, 55)), 1f);
            float a = rnd(b, i, 56) * 360f + t * 0.2f, d = R * 0.3f * Mathf.sqrt(rnd(b, i, 57));
            float h = frac * 46f;
            float s = Sky.project(b.x + Mathf.cosDeg(a) * d, b.y + Mathf.sinDeg(a) * d + h * 0.6f, h);
            float alpha = fade * Mathf.sin(frac * Mathf.PI);
            glow(Sky.px, Sky.py, 2.6f * s, 0.84f, 0.62f, 1f, alpha * 0.85f, Sky.zGlowLow + 0.2f);
        }
    }

    static void implosion(Blast b, float t, float R){
        float p = t / 10f;
        float r = R * 0.62f * (1f - p * p) + 5f;
        Draw.z(Sky.zGlowLow + 0.4f);
        Draw.blend(Blending.additive);
        Draw.color(1f, 0.9f, 0.6f, 0.4f + 0.5f * p);
        for(int i = 0; i < 30; i++){
            float a = (i + rnd(b, i, 58)) * 12f;
            float from = r * (1f + 0.3f * rnd(b, i, 59)), len = R * 0.16f * (1f - p * 0.7f);
            Lines.stroke(0.8f + 1.4f * p);
            Lines.line(b.x + Mathf.cosDeg(a) * from, b.y + Mathf.sinDeg(a) * from, b.x + Mathf.cosDeg(a) * (from + len), b.y + Mathf.sinDeg(a) * (from + len));
        }
        Lines.stroke(1.5f + 3f * p);
        Lines.circle(b.x, b.y, r);
        Draw.blend();
        glow(b.x, b.y, 10f + R * 0.2f * p, 1f, 0.95f, 0.75f, 0.5f + 0.5f * p, Sky.zGlowLow + 0.42f);
    }

    static void sphere(Blast b, float t, float R){
        if(t >= 46f) return;
        float grow = 1f - Mathf.pow(1f - Mathf.clamp(t / 20f), 3f);
        float p = Mathf.clamp((t - 8f) / 38f);
        float r = R * 0.34f * (0.25f + 0.75f * grow) * (1f + 0.15f * p);
        Draw.z(Sky.zGlowLow + 0.5f);
        Draw.color(1f, Mathf.lerp(1f, 0.82f, p), Mathf.lerp(0.97f, 0.4f, p), 0.95f * (1f - p * p));
        Fill.circle(b.x, b.y, r);
        glow(b.x, b.y, r * 2.2f, 1f, 0.9f, 0.58f, 0.95f * (1f - p), Sky.zGlowLow + 0.52f);
        if(t < 24f) glow(b.x, b.y, r * 1.7f, 1f, 0.98f, 0.92f, 0.8f * (1f - t / 24f), Sky.zGlowHigh);
    }

    /** Столб света вверх в первые мгновения ударного взрыва. */
    static void pillar(Blast b, float t, float R){
        if(t >= 70f) return;
        float grow = 1f - Mathf.pow(1f - Mathf.clamp(t / 14f), 2f);
        float fade = 1f - Mathf.clamp((t - 14f) / 56f);
        int n = 18;
        for(int i = 0; i < n; i++){
            float f = i / (float)n;
            float h = R * 1.5f * f * grow;
            float s = Sky.project(b.x + h * 0.16f, b.y + h * 0.7f, h);
            float w = R * 0.14f * (1f - f * 0.55f) * (0.4f + 0.6f * fade) * s;
            glow(Sky.px, Sky.py, w, 1f, 0.92f, 0.66f, 0.5f * fade * (1f - f), Sky.zGlowHigh + 0.02f);
        }
    }

    static void plasmaRing(Blast b, float t, float R){
        if(t >= 90f) return;
        float p = t / 90f, q = 1f - p;
        float r = R * 0.92f * (1f - q * q * q);
        int n = count(b, 60);
        float fade = q * q;
        Draw.z(Sky.zGlowLow + 0.3f);
        Draw.blend(Blending.additive);
        float px = 0f, py = 0f, first = 0f, firstY = 0f;
        int step = (int)(t / 4f);
        for(int i = 0; i <= n; i++){
            float a = i * 360f / n;
            float jitter = (rnd(b, (i % n) + step * 31, 60) - 0.5f) * R * 0.09f * p;
            float x = b.x + Mathf.cosDeg(a) * (r + jitter), y = b.y + Mathf.sinDeg(a) * (r + jitter);
            if(i == 0){
                first = x;
                firstY = y;
            }else{
                if(i == n){
                    x = first;
                    y = firstY;
                }
                Draw.color(1f, Mathf.lerp(0.9f, 0.45f, p), Mathf.lerp(0.55f, 0.15f, p), 0.85f * fade);
                Lines.stroke(1f + 4f * q);
                Lines.line(px, py, x, y);
            }
            px = x;
            py = y;
            if(i < n && i % 2 == 0){
                Draw.color(1f, Mathf.lerp(0.82f, 0.4f, p), 0.25f, 0.5f * fade);
                float s = (7f + 7f * rnd(b, i, 61)) * (0.5f + q);
                Draw.rect(soft, x, y, s * 2f, s * 2f);
            }
        }
        Draw.blend();
    }

    /** Низкий огненный купол (эрекирский и неоплазменный). */
    static void dome(Blast b, float t, float R){
        if(t >= 190f) return;
        int n = count(b, 46);
        float spread = 1f - (float)Math.exp(-t / 19f);
        for(int i = 0; i < n; i++){
            float a = rnd(b, i, 62) * 360f, u = Mathf.sqrt(rnd(b, i, 63));
            float d = R * 0.46f * u * spread;
            float h = R * 0.24f * (1f - u * u) * spread + t * 0.09f * rnd(b, i, 64);
            float temp = 0.98f - t / ((48f + 46f * rnd(b, i, 65)) * (b.type == FLUX ? 1.6f : 1f)) - u * 0.16f;
            float alpha = Mathf.clamp(t / 3f) * Mathf.clamp((190f - t) / 90f) * (0.45f + 0.55f * Mathf.clamp(temp / 0.45f));
            shade = (rnd(b, i, 73) - 0.4f) * 1.4f;
            puff(b, b.x + Mathf.cosDeg(a) * d, b.y + Mathf.sinDeg(a) * d, h, R * (0.075f + 0.07f * rnd(b, i, 66)) * (0.45f + 0.55f * spread), temp, alpha, i + 90);
        }
    }

    /** Дым, что ещё долго поднимается из воронки (эрекирский и неоплазменный). */
    static void smokePlume(Blast b, float t, float R){
        int n = count(b, 34);
        for(int i = 0; i < n; i++){
            float born = 8f + 260f * (i / (float)n);
            float age = t - born;
            if(age <= 0f || age >= 300f) continue;
            float a = rnd(b, i, 67) * 360f, d = R * 0.16f * rnd(b, i, 68) + age * 0.03f;
            float h = age * (0.22f + 0.14f * rnd(b, i, 69)) * Mathf.sqrt(R / 130f);
            float r = R * 0.06f + age * R * 0.00062f;
            float alpha = (b.type == NEOPLASM ? 0.56f : 0.74f) * Mathf.clamp(age / 14f) * Mathf.clamp((300f - age) / 170f) * Mathf.clamp((airLife - t) / 90f);
            shade = (rnd(b, i, 73) - 0.5f) * 1.5f + (b.type == NEOPLASM ? 0.7f : 0f);
            puff(b, b.x + Mathf.cosDeg(a) * d + Sky.breezeX * age * 0.6f, b.y + Mathf.sinDeg(a) * d + Sky.breezeY * age * 0.6f, h, r, 0.5f - age / 90f, alpha, i + 130);
        }
    }

    /** Летящие капли шлака с огненным хвостиком; упавшие рисует splats. */
    static void droplets(Blast b, float t, int n){
        if(t >= 100f) return;
        for(int i = 0; i < n; i++){
            float total = flight(b, i, 0.7f, 2.7f, 1.6f, 4.2f, t, 0.11f);
            if(t >= total) continue;
            float size = 1.6f + 2.2f * rnd(b, i, 15);
            float s = Sky.project(fx + fh * 0.1f, fy + fh * 0.55f, fh);
            float sx = Sky.px, sy = Sky.py;
            flight(b, i, 0.7f, 2.7f, 1.6f, 4.2f, Math.max(0f, t - 3.5f), 0.11f);
            Sky.project(fx + fh * 0.1f, fy + fh * 0.55f, fh);
            Draw.z(Sky.zGlowLow + 0.35f);
            Draw.color(1f, 0.5f, 0.1f, 0.85f);
            Lines.stroke(size * 1.1f * s);
            Lines.line(Sky.px, Sky.py, sx, sy);
            Draw.color(1f, 0.86f, 0.36f, 1f);
            Fill.circle(sx, sy, size * 0.85f * s);
            glow(sx, sy, size * 3.2f * s, 1f, 0.56f, 0.14f, 0.55f, Sky.zGlowLow + 0.36f);
        }
    }

    /**
     * Горящий цианоген: бирюзовые языки из реактора — этим эрекирский отличается от ударного. Рисуются обычным смешиванием
     * и дальше самого огня: сложением на ярко-оранжевом бирюза выбеливалась в жёлтый и пропадала.
     */
    static void jets(Blast b, float t, float R){
        if(t >= 46f) return;
        float p = t / 46f, fade = 1f - p * p;
        float out = 1f - Mathf.pow(1f - Mathf.clamp(t / 14f), 3f);
        int n = 11;
        for(int i = 0; i < n; i++){
            float a = (i + rnd(b, i, 70) * 0.8f) * 360f / n;
            float len = R * (0.72f + 0.55f * rnd(b, i, 71)) * out;
            //хвост отрывается от реактора и догоняет остриё
            float from = len * 0.78f * Mathf.clamp((t - 8f) / 38f);
            float w = R * (0.045f + 0.03f * rnd(b, i, 74)) * (1f - p * 0.55f);
            Draw.z(Sky.zGlowLow + 0.45f);
            Draw.color(0.16f, 0.86f, 0.76f, 0.92f * fade);
            tongue(b.x, b.y, a, from, len, w);
            Draw.z(Sky.zGlowLow + 0.46f);
            Draw.color(0.82f, 1f, 0.93f, fade);
            tongue(b.x, b.y, a, from, Mathf.lerp(from, len, 0.62f), w * 0.45f);
            glow(b.x + Mathf.cosDeg(a) * len * 0.8f, b.y + Mathf.sinDeg(a) * len * 0.8f, w * 2.6f, 0.2f, 1f, 0.82f, 0.45f * fade, Sky.zGlowLow + 0.47f);
        }
        glow(b.x, b.y, R * 0.42f * Mathf.clamp(t / 4f), 0.55f, 1f, 0.84f, 0.85f * Mathf.clamp(1f - t / 20f), Sky.zGlowLow + 0.5f);
    }

    /** Остроконечный язык вдоль луча: от from до to, самое широкое место ближе к хвосту. */
    static void tongue(float x, float y, float angle, float from, float to, float w){
        float cos = Mathf.cosDeg(angle), sin = Mathf.sinDeg(angle);
        float mid = Mathf.lerp(from, to, 0.35f);
        float mx = x + cos * mid, my = y + sin * mid, nx = -sin * w, ny = cos * w;
        Fill.tri(x + cos * from, y + sin * from, mx + nx, my + ny, mx - nx, my - ny);
        Fill.tri(mx + nx, my + ny, mx - nx, my - ny, x + cos * to, y + sin * to);
    }

    static void burst(Blast b, float t, float R){
        if(t >= 40f) return;
        float fade = 1f - t / 40f;
        float grow = 1f - Mathf.pow(1f - Mathf.clamp(t / 10f), 3f);
        glow(b.x, b.y, R * 0.5f * grow, 0.97f, 0.42f, 0.26f, 0.9f * fade * fade, Sky.zGlowLow);
        //мясистый пузырь, который лопается
        if(t < 14f){
            Draw.z(Sky.zGlowLow + 0.1f);
            float p = t / 14f;
            goo(b.x, b.y, R * 0.2f * (0.4f + p), 1f - p * p);
        }
        Draw.z(Sky.zGlowLow + 0.2f);
        Draw.color(0.93f, 0.4f, 0.25f, 0.9f * fade);
        for(int i = 0; i < 18; i++){
            float a = (i + rnd(b, i, 70)) * 20f;
            float from = R * 0.34f * grow * (0.5f + rnd(b, i, 71));
            Drawf.tri(b.x + Mathf.cosDeg(a) * from, b.y + Mathf.sinDeg(a) * from, 2.5f + 3f * fade, R * 0.14f * fade, a);
        }
    }

    /** Летящие комья неоплазмы; упавшие рисует organicSplats. */
    static void blobs(Blast b, float t, int n){
        if(t >= 90f) return;
        for(int i = 0; i < n; i++){
            float total = flight(b, i, 0.5f, 2.2f, 1.4f, 3.6f, t, 0.11f);
            if(t >= total) continue;
            float size = 2.4f + 3.2f * rnd(b, i, 15);
            float s = Sky.project(fx + fh * 0.1f, fy + fh * 0.55f, fh);
            float sx = Sky.px, sy = Sky.py;
            flight(b, i, 0.5f, 2.2f, 1.4f, 3.6f, Math.max(0f, t - 4f), 0.11f);
            Sky.project(fx + fh * 0.1f, fy + fh * 0.55f, fh);
            Draw.z(Sky.zHigh + 0.2f);
            //тянущаяся нить за комом
            Draw.color(0.6f, 0.12f, 0.14f, 0.9f);
            Lines.stroke(size * 0.7f * s);
            Lines.line(Sky.px, Sky.py, sx, sy);
            goo(Sky.px, Sky.py, size * 0.4f * s, 1f);
            goo(sx, sy, size * s, 1f);
        }
    }
}
