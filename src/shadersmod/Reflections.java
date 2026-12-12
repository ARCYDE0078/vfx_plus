package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Gl;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.Texture.TextureFilter;
import arc.graphics.Texture.TextureWrap;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.FrameBuffer;
import arc.graphics.gl.Shader;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.FloatSeq;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Liquids;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.TileChangeEvent;
import mindustry.game.EventType.TileFloorChangeEvent;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.type.Liquid;
import mindustry.world.Tile;
import mindustry.world.blocks.environment.Floor;

/**
 * Отражения в жидкостях. Отражение НЕ переворачиваем, а сдвигаем вниз на общий {@link #shift}: у юнитов,
 * пуль, эффектов и бликов он один и тот же, иначе отражения пуль летят не из отражения ствола
 * (перевёрнутый юнит смотрел в одну сторону, а отражения его пуль летели в другую — замечено в игре).
 *
 * Два прохода за кадр, оба внутри захвата сцены PostFx:
 *   {@link #zPass}  — сразу после пола: отражения юнитов. Юниты/постройки на воде дальше перекрывают их сами,
 *                     а ночная тьма карты гасит их как обычный пол (неосвещённый корпус и в воде тёмный);
 *   {@link #zLight} — после слоя света/тьмы: отражения пуль, эффектов и бликов. Ночная тьма кампании —
 *                     это смешивание «картинка·(1−a)», при a≈0.8 от отражения на уровне пола осталась бы пятая
 *                     часть; а отражённый свет и ночью свет. Поверх мира закрывать его приходится самим:
 *                     постройки — маской, юнитов — их силуэтами.
 *
 * Где жидкость — знает маска: текстура размером с карту, 1 тексель на тайл. Строится при загрузке мира,
 * точечно правится на TileFloorChangeEvent / TileChangeEvent (под постройкой отражения нет). Карта разбита
 * на куски 16×16 тайлов со счётчиком отражающих тайлов — по ним быстро решаем «есть ли вода в кадре /
 * под этим юнитом» без обхода всех тайлов.
 *
 * Свет высоко в небе (капсулы пусковых площадок с их огнями и факелом, искры высоко в шлейфе) так отражать нельзя:
 * общий сдвиг рассчитан на то, что стоит на земле, — вода под летящей капсулой светилась бы прямо под ней
 * (замечено в игре). Такие места рисующие отмечают {@link #noReflect}, и в проходе света их пули/эффекты/блики
 * из отражения вычитаются (маска в канале r буфера силуэтов, берётся в точке-ИСТОЧНИКЕ отражения).
 *
 * Что висит в воздухе по-настоящему высоко (летящие капсулы, снаряды «навесом»), отражается не общим сдвигом, а по
 * своей высоте (0.6.0): рисующие кладут готовый «зеркальный» спрайт через {@link #mirror} (точка уже отражённая —
 * ниже на 2·высоту, у капсулы ещё и ближе к центру экрана: зеркальная точка под водой дальше от камеры),
 * а свет этого спрайта — через {@link #mirrorLight}: он идёт в проход света (канал g буфера силуэтов) и ночью не гаснет.
 *
 * Работает только при включённом мастер-ключе мода. Ничего не рисует, если в кадре нет жидкости.
 */
final class Reflections{
    static final float zPass = Layer.floor + 0.5f;
    /** После lights::draw (Layer.light), но до конца захвата PostFx (light+5). */
    static final float zLight = Layer.light + 1f;
    /** Общий сдвиг отражения вниз, мировые единицы (тайл = 8). */
    static final float shift = 10f;
    /** Маску в GPU — не чаще раза в столько мс: при стройке у воды TileChangeEvent идут пачками. */
    static final long uploadEvery = 100;
    static final int chunk = 16;
    /** Больше — не строим маску (такие карты почти не встречаются, а текстура может не влезть в GPU телефона). */
    static final int maxMapSize = 4096;

    static Pixmap maskPix;
    static Texture maskTex;
    static int mw, mh, cw, ch, liquidTiles;
    static int[] chunks;
    static boolean dirty, needRebuild = true;
    static long lastUpload;
    /** Проход упал с исключением — больше не пытаемся до перезапуска игры. */
    static boolean broken, unitsBound;

    static FrameBuffer units;
    static final Rect view = new Rect();
    static float pStrength, pRipple;
    static final Cons<Unit> drawUnit = Reflections::drawUnit, drawOccluder = Reflections::drawOccluder;
    static final Cons<Tile> refresh = Reflections::refresh;
    /** Круги «неба» этого кадра: x, y, радиус, сила — см. noReflect. */
    static final FloatSeq sky = new FloatSeq(64);
    static long skyFrame = -1;
    /** Зеркальные спрайты этого кадра: регион + (x, y, ширина, высота, поворот, цвет упакованный). */
    static final Seq<TextureRegion> mirRegions = new Seq<>(false, 64, TextureRegion.class);
    static final FloatSeq mirData = new FloatSeq(384);
    /** Их свет: x, y, радиус, сила. Цвет один на всех — тёплый (факелы капсул, раскалённые снаряды). */
    static final FloatSeq mirLights = new FloatSeq(128);
    /** Зеркальные четырёхугольники (лента следа снаряда): 4 вершины, цвет упакованный, сила света — по 10 чисел. */
    static final FloatSeq mirQuads = new FloatSeq(640);
    static long mirFrame = -1;
    static final float mirR = 1f, mirG = 0.72f, mirB = 0.42f;

    private Reflections(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> needRebuild = true);
        Events.on(ResetEvent.class, e -> needRebuild = true);
        Events.on(TileFloorChangeEvent.class, e -> refresh(e.tile));
        //постройка встала/снесена. Многоклеточная при установке шлёт событие только за центр — обходим всю площадь;
        //при сносе событие приходит за каждый тайл отдельно (build там уже null)
        Events.on(TileChangeEvent.class, e -> {
            Tile t = e.tile;
            if(t == null || maskPix == null || needRebuild) return;
            if(t.build != null) t.getLinkedTiles(refresh);
            else refresh(t);
        });
    }

    /** Из PostFx.preDraw: прочитать настройки, при необходимости (пере)собрать маску. true — проход нужен. */
    static boolean prepare(){
        pStrength = FxSettings.get(FxSettings.reflect) / 100f;
        pRipple = FxSettings.get(FxSettings.ripple) / 100f;
        if(broken || pStrength <= 0.001f || Vars.state.isMenu()) return false;
        if(needRebuild){
            needRebuild = false;
            try{
                rebuild();
            }catch(Throwable t){
                Log.err("[VFX+] reflections: liquid mask failed", t);
                dispose();
            }
        }
        if(maskTex == null || liquidTiles <= 0) return false;
        Core.camera.bounds(view);
        return liquidIn(view.x, view.y, view.x + view.width, view.y + view.height);
    }

    static void dispose(){
        if(maskTex != null) maskTex.dispose();
        if(maskPix != null) maskPix.dispose();
        maskTex = null;
        maskPix = null;
        chunks = null;
        liquidTiles = 0;
    }

    static void rebuild(){
        dispose();
        int w = Vars.world.width(), h = Vars.world.height();
        if(w <= 0 || h <= 0 || w > maxMapSize || h > maxMapSize) return;
        mw = w;
        mh = h;
        cw = (w + chunk - 1) / chunk;
        ch = (h + chunk - 1) / chunk;
        chunks = new int[cw * ch];
        maskPix = new Pixmap(w, h);
        maskPix.fill(0);
        for(int y = 0; y < h; y++){
            for(int x = 0; x < w; x++){
                Tile t = Vars.world.tile(x, y);
                if(t == null) continue;
                int c = encodeTile(t);
                if(c != 0){
                    maskPix.set(x, y, c);
                    chunks[(y / chunk) * cw + x / chunk]++;
                    liquidTiles++;
                }
            }
        }
        //пустую маску не грузим в GPU: на сухих картах отражения стоят ноль
        if(liquidTiles <= 0) return;
        maskTex = new Texture(maskPix);
        maskTex.setFilter(TextureFilter.linear);
        maskTex.setWrap(TextureWrap.clampToEdge);
        dirty = false;
    }

    static void refresh(Tile t){
        if(t == null || maskPix == null || needRebuild) return;
        int x = t.x, y = t.y;
        if(x < 0 || y < 0 || x >= mw || y >= mh) return;
        int before = maskPix.get(x, y), after = encodeTile(t);
        if(before == after) return;
        maskPix.set(x, y, after);
        int ci = (y / chunk) * cw + x / chunk;
        if(before == 0 && after != 0){
            chunks[ci]++;
            liquidTiles++;
        }else if(before != 0 && after == 0){
            chunks[ci]--;
            liquidTiles--;
        }
        if(maskTex == null){
            //на сухой карте впервые появилась жидкость (редактор, логика карты) — пересобрать целиком
            needRebuild = true;
        }else{
            dirty = true;
        }
    }

    /** Есть ли жидкие тайлы в прямоугольнике мира (по кускам 16×16 — с запасом, это быстрый фильтр). */
    static boolean liquidIn(float x0, float y0, float x1, float y1){
        if(chunks == null) return false;
        float span = chunk * Vars.tilesize;
        int cx0 = Mathf.clamp((int)Math.floor((x0 + 4f) / span), 0, cw - 1), cx1 = Mathf.clamp((int)Math.floor((x1 + 4f) / span), 0, cw - 1);
        int cy0 = Mathf.clamp((int)Math.floor((y0 + 4f) / span), 0, ch - 1), cy1 = Mathf.clamp((int)Math.floor((y1 + 4f) / span), 0, ch - 1);
        for(int cy = cy0; cy <= cy1; cy++){
            for(int cx = cx0; cx <= cx1; cx++){
                if(chunks[cy * cw + cx] > 0) return true;
            }
        }
        return false;
    }

    /** Под постройкой и стеной воды не видно — там отражения нет. */
    static int encodeTile(Tile t){
        if(t.build != null || t.block().solid) return 0;
        return encode(t.floor());
    }

    /**
     * Цвет маски для пола: rgb = оттенок·сила, a = рябь. 0 — не жидкость.
     * Оттенок нормирован по максимальному каналу, чтобы шейдер мог восстановить силу как max(r,g,b).
     */
    static int encode(Floor f){
        if(f == null || !f.isLiquid) return 0;
        Liquid l = f.liquidDrop;
        float r, g, b, str, rip;
        if(l == Liquids.water){
            //глубокая вода — тёмная и зеркальная, мелководье — видно дно, отражает слабее
            r = 0.80f; g = 0.92f; b = 1f;
            str = f.shallow ? 0.36f : f.isDeep() ? 0.62f : 0.5f;
            rip = 0.7f;
        }else if(l == Liquids.oil){
            //нефть/дёготь: тёмная глянцевая плёнка — сильное, почти неподвижное отражение
            r = 0.9f; g = 0.82f; b = 0.72f;
            str = 0.62f;
            rip = 0.2f;
        }else if(l == Liquids.slag){
            //шлак сам светится: отражение слабое и тёплое, зато сильно дрожит (марево)
            r = 1f; g = 0.62f; b = 0.32f;
            str = 0.3f;
            rip = 1f;
        }else if(l == Liquids.cryofluid){
            r = 0.7f; g = 0.95f; b = 1f;
            str = 0.55f;
            rip = 0.45f;
        }else if(l == Liquids.arkycite){
            r = 0.78f; g = 1f; b = 0.72f;
            str = 0.45f;
            rip = 0.5f;
        }else if(l != null){
            r = Mathf.lerp(1f, l.color.r, 0.4f);
            g = Mathf.lerp(1f, l.color.g, 0.4f);
            b = Mathf.lerp(1f, l.color.b, 0.4f);
            str = 0.42f;
            rip = 0.6f;
        }else{
            r = g = b = 1f;
            str = 0.4f;
            rip = 0.6f;
        }

        //собственный цвет пола слегка подкрашивает: заражённая вода — сиреневая, песчаная — теплее
        Color mc = f.mapColor;
        float mm = Math.max(mc.r, Math.max(mc.g, mc.b));
        if(mm > 0.05f){
            r = Mathf.lerp(r, mc.r / mm, 0.2f);
            g = Mathf.lerp(g, mc.g / mm, 0.2f);
            b = Mathf.lerp(b, mc.b / mm, 0.2f);
        }
        float max = Math.max(r, Math.max(g, b));
        r = r / max * str;
        g = g / max * str;
        b = b / max * str;
        return Color.rgba8888(r, g, b, rip);
    }

    /** Проход 1 (слой zPass, scene привязан): отражения юнитов. */
    static void pass(){
        if(!PostFx.capturing || maskTex == null) return;
        Core.camera.bounds(view);
        if(dirty && Time.timeSinceMillis(lastUpload) >= uploadEvery){
            maskTex.draw(maskPix);
            dirty = false;
            lastUpload = Time.millis();
        }

        //сдвинутые иконки юнитов в буфер половинного разрешения (отражение и так размыто рябью).
        //Отражение лежит НИЖЕ юнита — берём юнитов и чуть выше кадра
        renderUnits(drawUnit, view.x - 40f, view.y - 40f, view.width + 80f, view.height + 80f + shift);
        shade(false);
    }

    /** Проход 2 (слой zLight, после тьмы): отражённый свет — пули и эффекты этого кадра, блики прошлого. */
    static void lightPass(){
        if(!PostFx.capturing || maskTex == null || units == null) return;
        boolean em = PostFx.emCaptured, glow = PostFx.glowReady;
        if(!em && !glow) return;
        Core.camera.bounds(view);
        //тот же буфер, теперь под силуэты юнитов над жидкостью: они стоят поверх своего отражения
        renderUnits(drawOccluder, view.x - 40f, view.y - 40f, view.width + 80f, view.height + 80f);
        shade(true);
    }

    /**
     * Из Trigger.draw (до отрисовки слоёв, тот же кадр): свет вокруг (x, y) радиусом r висит высоко — в воду его
     * не отражать. a — сила (0..1; у земли отражение честное — пусть плавно возвращается). Пишем всегда, даже без
     * воды в кадре: это пара чисел, а список сам сбрасывается на новом кадре.
     */
    static void noReflect(float x, float y, float r, float a){
        long f = Core.graphics.getFrameId();
        if(f != skyFrame){
            sky.clear();
            skyFrame = f;
        }
        if(a > 0.01f && r > 0f) sky.add(x, y, r, Math.min(a, 1f));
    }

    /** Отражения в этом кадре вообще рисуются (зовут из Trigger.draw: preDraw уже решил). */
    static boolean active(){
        return PostFx.frameOn && PostFx.reflOn && !broken;
    }

    static void mirrorFrame(){
        long f = Core.graphics.getFrameId();
        if(f != mirFrame){
            mirRegions.clear();
            mirData.clear();
            mirLights.clear();
            mirQuads.clear();
            mirFrame = f;
        }
    }

    /**
     * Из Trigger.draw: спрайт отражения, уже в отражённой точке (x, y), — рисуется в проходе юнитов поверх воды.
     * Вне жидкости (по кускам маски) сразу отбрасываем. color — упакованный (Color.toFloatBits).
     */
    static void mirror(TextureRegion r, float x, float y, float w, float h, float rot, float color){
        if(r == null || !active()) return;
        float e = Math.max(w, h) * 0.75f;
        if(!liquidIn(x - e, y - e, x + e, y + e)) return;
        mirrorFrame();
        mirRegions.add(r);
        mirData.add(x, y, w, h);
        mirData.add(rot, color);
    }

    /**
     * Из Trigger.draw: кусок зеркальной ленты (след снаряда), вершины уже отражённые. Есть ли под лентой жидкость,
     * проверяет вызывающий (один раз на всю ленту). light — сила её свечения в проходе света (0 — не светится).
     */
    static void mirrorQuad(float x1, float y1, float x2, float y2, float x3, float y3, float x4, float y4, float color, float light){
        if(!active()) return;
        mirrorFrame();
        mirQuads.add(x1, y1, x2, y2);
        mirQuads.add(x3, y3, x4, y4);
        mirQuads.add(color, light);
    }

    /** Свет отражения (факел капсулы, раскалённый снаряд) в отражённой точке: мягкое пятно радиусом r. */
    static void mirrorLight(float x, float y, float r, float a){
        if(a <= 0.01f || r <= 0f || !active()) return;
        if(!liquidIn(x - r, y - r, x + r, y + r)) return;
        mirrorFrame();
        mirLights.add(x, y, r, Math.min(a, 1f));
    }

    static void drawMirrors(){
        if(mirFrame != Core.graphics.getFrameId()) return;
        float[] q = mirQuads.items;
        for(int i = 0; i + 9 < mirQuads.size; i += 10){
            Draw.color(q[i + 8]);
            Fill.quad(q[i], q[i + 1], q[i + 2], q[i + 3], q[i + 4], q[i + 5], q[i + 6], q[i + 7]);
        }
        float[] a = mirData.items;
        for(int i = 0; i < mirRegions.size; i++){
            int o = i * 6;
            Draw.color(a[o + 5]);
            Draw.rect(mirRegions.items[i], a[o], a[o + 1], a[o + 2], a[o + 3], a[o + 4]);
        }
        Draw.color();
    }

    /** Проход света: в канал g буфера силуэтов (он там чистый) — шейдер прибавит его тёплым светом. */
    static void drawMirrorLights(){
        if(mirFrame != Core.graphics.getFrameId() || (mirLights.size == 0 && mirQuads.size == 0)) return;
        Draw.flush();
        Gl.colorMask(false, true, false, false);
        Draw.blend(Blending.additive);
        TextureRegion soft = Puffs.soft();
        float[] a = mirLights.items;
        for(int i = 0; i + 3 < mirLights.size; i += 4){
            Draw.color(1f, 1f, 1f, a[i + 3]);
            Draw.rect(soft, a[i], a[i + 1], a[i + 2] * 2f, a[i + 2] * 2f);
        }
        float[] q = mirQuads.items;
        for(int i = 0; i + 9 < mirQuads.size; i += 10){
            if(q[i + 9] <= 0.01f) continue;
            Draw.color(1f, 1f, 1f, q[i + 9]);
            Fill.quad(q[i], q[i + 1], q[i + 2], q[i + 3], q[i + 4], q[i + 5], q[i + 6], q[i + 7]);
        }
        Draw.flush();
        Draw.blend();
        Gl.colorMask(true, true, true, true);
    }

    static void renderUnits(Cons<Unit> draw, float x, float y, float w, float h){
        int bw = Math.max(PostFx.scene.getWidth() / 2, 2), bh = Math.max(PostFx.scene.getHeight() / 2, 2);
        units = PostFx.fit(units, bw, bh);
        units.begin(Color.clear);
        unitsBound = true;
        Draw.blend();
        Groups.unit.intersect(x, y, w, h, draw);
        if(draw == drawUnit) drawMirrors();
        //проход света: в канал r (силуэты там чёрные) — маска «неба», только в него; в канал g — свет зеркальных спрайтов
        if(draw == drawOccluder && sky.size > 0 && skyFrame == Core.graphics.getFrameId()) drawSky();
        if(draw == drawOccluder) drawMirrorLights();
        Draw.color();
        units.end();
        unitsBound = false;
    }

    static void drawSky(){
        Draw.flush();
        Gl.colorMask(true, false, false, false);
        TextureRegion soft = Puffs.soft();
        float[] a = sky.items;
        for(int i = 0; i + 3 < sky.size; i += 4){
            Draw.color(1f, 1f, 1f, a[i + 3]);
            Draw.rect(soft, a[i], a[i + 1], a[i + 2] * 2f, a[i + 2] * 2f);
        }
        Draw.flush();
        Gl.colorMask(true, true, true, true);
    }

    /** Полноэкранный проход в сцену. light=false — юниты, true — свет (буфер units = силуэты-заслонки). */
    static void shade(boolean light){
        Shader s = FxShaders.reflect;
        boolean em = light && PostFx.emCaptured, glow = light && PostFx.glowReady;
        maskTex.bind(3);
        (glow ? PostFx.pyr[0] : units).getTexture().bind(2);
        (em ? PostFx.emissive : units).getTexture().bind(1);
        units.getTexture().bind(0);

        s.bind();
        s.setUniformi("u_texture", 0);
        s.setUniformi("u_emissive", 1);
        s.setUniformi("u_glow", 2);
        s.setUniformi("u_mask", 3);
        s.setUniformf("u_cam", Core.camera.position.x, Core.camera.position.y);
        s.setUniformf("u_size", Core.camera.width, Core.camera.height);
        //буфер пуль/эффектов снят в этом же кадре этой же камерой, bloom — в прошлом
        s.setUniformf("u_emCam", Core.camera.position.x, Core.camera.position.y);
        s.setUniformf("u_emSize", Core.camera.width, Core.camera.height);
        s.setUniformf("u_prevCam", PostFx.prevCamX, PostFx.prevCamY);
        s.setUniformf("u_prevSize", PostFx.prevCamW, PostFx.prevCamH);
        s.setUniformf("u_tiles", mw, mh);
        s.setUniformf("u_time", (Time.time / 60f) % 3600f);
        s.setUniformf("u_ripple", pRipple);
        s.setUniformf("u_strength", pStrength);
        s.setUniformf("u_unitI", light ? 0f : 0.85f);
        s.setUniformf("u_occl", light ? 1f : 0f);
        s.setUniformf("u_sky", light ? 1f : 0f);
        s.setUniformf("u_emI", em ? 0.9f : 0f);
        s.setUniformf("u_glowI", glow ? PostFx.pBloom * 0.8f : 0f);
        s.setUniformf("u_shift", shift);
        s.setUniformf("u_glowStep", 7f);
        s.setUniformf("u_mirrorCol", mirR * 1.3f, mirG * 1.3f, mirB * 1.3f);

        //премультиплицированная альфа: юниты заменяют цвет воды на долю альфы, свет (альфа 0) просто прибавляется.
        //Альфу сцены не трогаем (она непрозрачная, композит PostFx на неё не смотрит, но мало ли)
        Gl.enable(Gl.blend);
        Gl.blendFuncSeparate(Gl.one, Gl.oneMinusSrcAlpha, Gl.zero, Gl.one);
        PostFx.quad.render(s);
        Blending.normal.apply();
    }

    /** После исключения посреди прохода: вернуть привязку буфера, чтобы сцена дорисовалась. */
    static void recover(){
        Gl.colorMask(true, true, true, true);
        Draw.blend();
        Draw.color();
        if(unitsBound && units != null){
            unitsBound = false;
            units.end();
        }
    }

    static void drawUnit(Unit u){
        TextureRegion r = icon(u);
        if(r == null) return;
        float w = r.width * r.scl(), h = r.height * r.scl();
        float y = u.y - shift;
        if(!liquidIn(u.x - w / 2f, y - h / 2f, u.x + w / 2f, y + h / 2f)) return;

        //самолёт высоко — отражается бледнее. Сдвиг у всех один: отражения его ракет должны вылетать из него
        Draw.color(1f, 1f, 1f, u.isFlying() ? 0.55f : 1f);
        //не зеркалим: та же ориентация, что у пуль в буфере свечения
        Draw.rect(r, u.x, y, w, h, u.rotation - 90f);
    }

    /** Силуэт юнита над жидкостью — заслонка для отражённого света (только альфа, цвет чёрный). */
    static void drawOccluder(Unit u){
        TextureRegion r = icon(u);
        if(r == null) return;
        float w = r.width * r.scl(), h = r.height * r.scl();
        if(!liquidIn(u.x - w / 2f, u.y - h / 2f, u.x + w / 2f, u.y + h / 2f)) return;
        //чёрный: канал r этого буфера — маска «неба» (drawSky), силуэт должен быть только в альфе
        Draw.color(0f, 0f, 0f, 1f);
        Draw.rect(r, u.x, u.y, w, h, u.rotation - 90f);
    }

    static TextureRegion icon(Unit u){
        if(u.type == null || !u.type.drawBody) return null;
        if(u.inFogTo(Vars.player.team())) return null;
        TextureRegion r = u.type.fullIcon;
        return r == null || !r.found() ? null : r;
    }
}
