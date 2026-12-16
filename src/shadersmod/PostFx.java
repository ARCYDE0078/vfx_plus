package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Gl;
import arc.graphics.Texture;
import arc.graphics.Texture.TextureFilter;
import arc.graphics.Texture.TextureWrap;
import arc.graphics.g2d.Bloom;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.ScreenQuad;
import arc.graphics.gl.FrameBuffer;
import arc.graphics.gl.Shader;
import arc.math.Mathf;
import mindustry.game.EventType.Trigger;
import mindustry.graphics.Layer;

import static mindustry.Vars.disableUI;
import static mindustry.Vars.renderer;

/**
 * Пост-обработка МИРА (HUD не трогаем: интерфейс рисуется уже после Renderer.draw()).
 *
 * Как встраиваемся в кадр (Renderer.draw → отсортированные по слою запросы Draw.draw):
 *   -10.5 (до фона)          — начать захват всего мира в свой буфер scene;
 *   bullet-0.03 … effect+0.03 — пули и эффекты дополнительно ловим в буфер emissive: это главный источник
 *                               свечения (как у ванильного bloom), потом кладём их обратно в scene;
 *   light+5 = 145            — закончить захват ПОСЛЕ света/тьмы (140), иначе ночь карты гасила бы
 *                               свечение, а в референсе оно как раз ярче всего ночью; но ДО ников (150),
 *                               тумана войны (155) и оверлеев клиента (160) — их не красим.
 * Затем: яркий проход → пирамида размытий (bloom) → лучи-звёзды → цветокор+виньетка прямо в экран.
 * Лучи (крест на каждой яркой точке) с 0.5.6 по умолчанию выключены (отзыв: «крест свечения убрать вообще»,
 * потом — «добавь настройку»): при силе 0 их буферы не заводятся и проходы не идут.
 *
 * Ванильный bloom на время кадра выключаем (renderer.bloom = null в preDraw, вернуть в postDraw), иначе
 * свечение задвоится; саму настройку игрока не трогаем.
 *
 * Границы слоёв держим не ближе ±1 к щитам (125) и лучам стройки (122): форк-клиент пропускает эти проходы,
 * если в окне ±1 нет ничего, кроме их собственных двух запросов.
 */
final class PostFx{
    static final float zBegin = Layer.background - 0.5f;
    static final float zEmBegin = Layer.bullet - 0.03f;
    static final float zEmEnd = Layer.effect + 0.03f;
    static final float zEnd = Layer.light + 5f;

    static final int maxLevels = 6;
    /** Сколько проходов на один луч: шаг 1, 4, 16 → длина до 63 текселей. */
    static final int streakPasses = 3;

    // тени холоднее (индиго), свет теплее — направление тонирования из референса
    static final float[] shadowTint = {0.86f, 0.92f, 1.18f};
    static final float[] highlightTint = {1.12f, 1.02f, 0.86f};

    static FrameBuffer scene, emissive, starSrc, starPing, starPong, starAcc;
    static final FrameBuffer[] pyr = new FrameBuffer[maxLevels];
    static ScreenQuad quad;

    /** Эффекты в этом кадре включены (решается в preDraw, чтобы draw/postDraw работали согласованно). */
    static boolean frameOn;
    static boolean glowOn, bloomOn, starsOn;
    static boolean capturing, capturingEm;
    static Bloom stolenBloom;

    /** Отражения в кадре нужны (в кадре есть жидкость). */
    static boolean reflOn;
    /** pyr[0] — с прошлого кадра и годится для отражений (не было ресайза, bloom был вкл); emissive снят в этом кадре. */
    static boolean glowReady, emCaptured, resized;
    /** Камера прошлого кадра: буферы прошлого кадра сняты ею. */
    static float prevCamX, prevCamY, prevCamW = 1f, prevCamH = 1f;

    // значения настроек на текущий кадр
    static float pBloom, pThreshold, pSceneGlow, pStars, pDecay, pAngle, pExposure, pContrast, pSaturation, pToning, pVignette;
    static int pLevels, pAxes, pDiv;

    private PostFx(){}

    static void init(){
        Events.run(Trigger.preDraw, PostFx::preDraw);
        Events.run(Trigger.draw, PostFx::onDraw);
        Events.run(Trigger.postDraw, PostFx::postDraw);
    }

    static void preDraw(){
        frameOn = false;
        reflOn = false;
        // пикселизация захватывает мир своим буфером на тех же слоях — вложиться корректно нельзя, просто не мешаем;
        // disableUI = снимок всей карты: там свой огромный буфер, экранного размера наш захват его бы испортил
        if(!FxSettings.on() || renderer.pixelate || disableUI || Core.graphics.getWidth() < 8 || Core.graphics.getHeight() < 8 || !FxShaders.ready()){
            //кадр без нас: буферы прошлого кадра устареют
            glowReady = false;
            return;
        }

        readSettings();
        frameOn = true;
        reflOn = Reflections.prepare();

        if(glowOn && renderer.bloom != null){
            stolenBloom = renderer.bloom;
            renderer.bloom = null;
        }
    }

    static void postDraw(){
        if(stolenBloom != null){
            if(renderer.bloom == null) renderer.bloom = stolenBloom;
            stolenBloom = null;
        }
        // страховка: если конец захвата почему-то не выполнился, не оставлять экран привязанным к нашему буферу
        if(capturing) end();
    }

    static void readSettings(){
        pBloom = FxSettings.get(FxSettings.bloom) / 100f;
        pLevels = Mathf.clamp(FxSettings.get(FxSettings.radius), 3, maxLevels);
        pThreshold = FxSettings.get(FxSettings.threshold) / 100f;
        pSceneGlow = FxSettings.get(FxSettings.sceneGlow) / 100f;
        pDiv = FxSettings.get(FxSettings.quality) >= 1 ? 2 : 4;

        pStars = FxSettings.get(FxSettings.stars) / 100f;
        // длина 10..100% → затухание на тексель 0.82..0.97 (чем ближе к 1, тем длиннее луч)
        pDecay = 0.80f + 0.17f * Mathf.clamp(FxSettings.get(FxSettings.starLength) / 100f, 0.1f, 1f);
        pAxes = Mathf.clamp(FxSettings.get(FxSettings.starRays), 2, 4);
        pAngle = FxSettings.get(FxSettings.starAngle);

        pExposure = FxSettings.get(FxSettings.exposure) / 100f;
        pContrast = FxSettings.get(FxSettings.contrast) / 100f;
        pSaturation = FxSettings.get(FxSettings.saturation) / 100f;
        pToning = FxSettings.get(FxSettings.toning) / 100f;
        pVignette = FxSettings.get(FxSettings.vignette) / 100f;

        bloomOn = pBloom > 0.001f;
        starsOn = pStars > 0.001f;
        glowOn = bloomOn || starsOn;
    }

    static void onDraw(){
        if(!frameOn) return;
        //Draw.draw сам не трогает z, но всё, что ставим в Trigger.draw, обязано вернуть z как было —
        //иначе следующая отрисовка (чужой мод, ванильный код) уедет не на свой слой
        float z = Draw.z();
        Draw.draw(zBegin, PostFx::begin);
        if(reflOn){
            Draw.draw(Reflections.zPass, PostFx::reflections);
            Draw.draw(Reflections.zLight, PostFx::reflectionsLight);
        }
        //буфер пуль/эффектов нужен и для отражений следующего кадра
        if(glowOn || reflOn){
            Draw.draw(zEmBegin, PostFx::beginEmissive);
            Draw.draw(zEmEnd, PostFx::endEmissive);
        }
        Draw.draw(zEnd, PostFx::end);
        Draw.z(z);
    }

    static void begin(){
        if(capturing) return;
        resized = false;
        ensureBuffers(Core.graphics.getWidth(), Core.graphics.getHeight());
        //после ресайза в буферах мусор — для отражений этого кадра прошлого кадра нет
        if(resized) glowReady = false;
        scene.begin();
        Gl.clearColor(0f, 0f, 0f, 1f);
        Gl.clear(Gl.colorBufferBit);
        capturing = true;
    }

    static void beginEmissive(){
        if(!capturing || capturingEm) return;
        //буфер вкладывается в scene: end() вернёт привязку именно к scene
        emissive.begin(Color.clear);
        capturingEm = true;
        emCaptured = true;
    }

    static void endEmissive(){
        if(!capturingEm) return;
        emissive.end();
        capturingEm = false;

        //пули и эффекты обратно в сцену. Буфер чистили прозрачным → цвет в нём уже умножен на альфу,
        //поэтому смешивание (1, 1-a), а не обычное (a, 1-a), иначе края стали бы темнее
        Gl.enable(Gl.blend);
        Gl.blendFuncSeparate(Gl.one, Gl.oneMinusSrcAlpha, Gl.one, Gl.oneMinusSrcAlpha);
        emissive.getTexture().bind(0);
        FxShaders.copy.bind();
        FxShaders.copy.setUniformi("u_texture", 0);
        quad.render(FxShaders.copy);
        Blending.normal.apply();

        //сопла авиации ванильно рисуются вне захвата (на слое юнита) — их копию кладём ТОЛЬКО в буфер свечения,
        //уже после возврата буфера в сцену: на картинке не задваиваются, а bloom и отражение в жидкости получают
        if(Engines.glowCount > 0){
            emissive.begin();
            Engines.drawGlows();
            emissive.end();
        }
    }

    static void end(){
        if(!capturing) return;
        if(capturingEm) endEmissive();
        scene.end();
        capturing = false;
        process();

        //что из этого кадра пригодится отражениям следующего
        emCaptured = false;
        glowReady = glowOn && bloomOn;
        prevCamX = Core.camera.position.x;
        prevCamY = Core.camera.position.y;
        prevCamW = Core.camera.width;
        prevCamH = Core.camera.height;
    }

    static void reflections(){
        reflectionsSafe(false);
    }

    static void reflectionsLight(){
        reflectionsSafe(true);
    }

    static void reflectionsSafe(boolean light){
        if(Reflections.broken) return;
        try{
            if(light) Reflections.lightPass();
            else Reflections.pass();
        }catch(Throwable t){
            //не ронять кадр: выключаем отражения до перезапуска и пишем причину
            arc.util.Log.err("[VFX+] reflections failed, disabled for this session", t);
            Reflections.broken = true;
            Reflections.recover();
            Blending.normal.apply();
        }
    }

    /** Всё, что после захвата: свечение, лучи, итоговая картинка в текущую цель (обычно экран). */
    static void process(){
        //марево плавилен — пока смешивание ещё включено: это обычная отрисовка батчем в свой маленький буфер
        boolean haze = Haze.render();

        Gl.disable(Gl.blend);

        if(glowOn){
            //1. яркое → уровень 0 (1/2 или 1/4 экрана)
            FrameBuffer p0 = pyr[0];
            p0.begin();
            emissive.getTexture().bind(1);
            scene.getTexture().bind(0);
            Shader s = FxShaders.bright;
            s.bind();
            s.setUniformi("u_texture", 0);
            s.setUniformi("u_emissive", 1);
            s.setUniformf("u_texel", 1f / scene.getWidth(), 1f / scene.getHeight());
            s.setUniformf("u_threshold", pThreshold);
            s.setUniformf("u_sceneGain", pSceneGlow);
            s.setUniformf("u_emThreshold", 0.5f);
            s.setUniformf("u_emGain", 1.6f);
            s.setUniformf("u_scale", 1f / pLevels);
            quad.render(s);
            p0.end();

            //2. пирамида вниз
            for(int i = 1; i < pLevels; i++){
                close(pyr[i], open(pyr[i], FxShaders.down, pyr[i - 1]));
            }

            //3. лучи — из уровня 1/4 экрана, пока пирамида ещё не сложена
            if(starsOn) stars();

            //4. пирамида вверх: каждый уровень аддитивно кладём на уровень выше → в pyr[0] сумма всех радиусов
            if(bloomOn){
                Gl.enable(Gl.blend);
                Gl.blendFunc(Gl.one, Gl.one);
                for(int i = pLevels - 2; i >= 0; i--){
                    close(pyr[i], open(pyr[i], FxShaders.up, pyr[i + 1]));
                }
                Gl.disable(Gl.blend);
            }
        }

        //5. итог: смешивание выключено — кадр мира непрозрачный, перекрываем им всё
        if(haze) Haze.buffer.getTexture().bind(3);
        if(starsOn) starAcc.getTexture().bind(2);
        if(bloomOn) pyr[0].getTexture().bind(1);
        scene.getTexture().bind(0);
        Shader c = FxShaders.composite;
        c.bind();
        c.setUniformi("u_texture", 0);
        c.setUniformi("u_bloom", 1);
        c.setUniformi("u_stars", 2);
        c.setUniformi("u_haze", 3);
        c.setUniformf("u_hazeScale", haze ? 2f * Haze.shift / Core.camera.width : 0f, haze ? 2f * Haze.shift / Core.camera.height : 0f);
        c.setUniformf("u_bloomI", bloomOn ? pBloom : 0f);
        c.setUniformf("u_starI", starsOn ? pStars : 0f);
        c.setUniformf("u_exposure", pExposure);
        c.setUniformf("u_contrast", pContrast);
        c.setUniformf("u_saturation", pSaturation);
        c.setUniformf("u_toning", pToning);
        c.setUniformf("u_vignette", pVignette);
        c.setUniformf("u_aspect", (float)scene.getWidth() / scene.getHeight(), 1f);
        c.setUniformf("u_shadow", shadowTint[0], shadowTint[1], shadowTint[2]);
        c.setUniformf("u_highlight", highlightTint[0], highlightTint[1], highlightTint[2]);
        Blasts.uniforms(c);
        ShieldFx.uniforms(c);
        quad.render(c);

        //батч сам ставит своё смешивание при каждом flush, но лучше не оставлять GL в чужом состоянии
        Blending.normal.apply();
    }

    /**
     * Лучи-звёзды (стрик-фильтр Кавасе): по каждой оси 3 прохода с растущим шагом, последний проход
     * сразу аддитивно в starAcc. Источник — только компактные яркие точки (уровень минус следующий уровень).
     */
    static void stars(){
        int lv = Math.min(starLevel(), pLevels - 2);
        FrameBuffer src = pyr[lv], blurred = pyr[lv + 1];

        starSrc.begin();
        blurred.getTexture().bind(1);
        src.getTexture().bind(0);
        Shader s = FxShaders.starSrc;
        s.bind();
        s.setUniformi("u_texture", 0);
        s.setUniformi("u_blurred", 1);
        s.setUniformf("u_unscale", pLevels);
        s.setUniformf("u_threshold", 0.25f);
        s.setUniformf("u_highpass", 0.9f);
        quad.render(s);
        starSrc.end();

        //не нормируем ядро: тогда точка даёт луч яркостью ≈ gain³·decay^расстояние от своей.
        //Широкие пятна сюда почти не попадают (их срезал высокочастотный источник), так что пересвета нет
        float gain = 0.85f;
        float w = starSrc.getWidth(), h = starSrc.getHeight();

        for(int a = 0; a < pAxes; a++){
            float angle = pAngle + a * 180f / pAxes;
            float dx = Mathf.cosDeg(angle) / w, dy = Mathf.sinDeg(angle) / h;
            for(int p = 0; p < streakPasses; p++){
                FrameBuffer from = p == 0 ? starSrc : p == 1 ? starPing : starPong;
                FrameBuffer to = p == 0 ? starPing : p == 1 ? starPong : starAcc;
                boolean last = p == streakPasses - 1;
                //первая ось затирает starAcc целиком (вместо отдельной очистки), следующие — складываются
                if(last && a > 0){
                    Gl.enable(Gl.blend);
                    Gl.blendFunc(Gl.one, Gl.one);
                }
                float step = (float)Math.pow(4, p);
                Shader st = open(to, FxShaders.streak, from);
                st.setUniformf("u_step", dx * step, dy * step);
                st.setUniformf("u_falloff", (float)Math.pow(pDecay, step));
                st.setUniformf("u_gain", gain);
                close(to, st);
                if(last && a > 0) Gl.disable(Gl.blend);
            }
        }
    }

    /** Уровень пирамиды размером ~1/4 экрана: на нём лучи и считаем. */
    static int starLevel(){
        return pDiv == 2 ? 1 : 0;
    }

    static Shader open(FrameBuffer target, Shader s, FrameBuffer src){
        target.begin();
        src.getTexture().bind(0);
        s.bind();
        s.setUniformi("u_texture", 0);
        s.setUniformf("u_texel", 1f / src.getWidth(), 1f / src.getHeight());
        return s;
    }

    static void close(FrameBuffer target, Shader s){
        quad.render(s);
        target.end();
    }

    static void ensureBuffers(int w, int h){
        if(quad == null) quad = new ScreenQuad();
        scene = fit(scene, w, h);
        emissive = fit(emissive, w, h);
        for(int i = 0; i < pLevels; i++){
            int d = pDiv << i;
            pyr[i] = fit(pyr[i], Math.max(w / d, 2), Math.max(h / d, 2));
        }
        if(starsOn){
            FrameBuffer base = pyr[Math.min(starLevel(), pLevels - 2)];
            int sw = base.getWidth(), sh = base.getHeight();
            starSrc = fit(starSrc, sw, sh);
            starPing = fit(starPing, sw, sh);
            starPong = fit(starPong, sw, sh);
            starAcc = fit(starAcc, sw, sh);
        }
    }

    static FrameBuffer fit(FrameBuffer fb, int w, int h){
        if(fb == null){
            fb = new FrameBuffer(w, h);
        }else if(fb.getWidth() == w && fb.getHeight() == h){
            return fb;
        }else{
            fb.resize(w, h);
        }
        resized = true;
        Texture t = fb.getTexture();
        t.setFilter(TextureFilter.linear);
        t.setWrap(TextureWrap.clampToEdge);
        return fb;
    }
}
