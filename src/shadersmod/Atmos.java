package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import arc.util.noise.Simplex;
import mindustry.Vars;
import mindustry.content.Weathers;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Groups;
import mindustry.gen.Sounds;
import mindustry.gen.WeatherState;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.Weather;
import mindustry.type.weather.RainWeather;
import mindustry.world.Tile;

/**
 * Атмосферная погода — поверх ванильной (её частицы не трогаем, добавляем то, чего у неё нет):
 *  - дождь: пасмурный холодный полумрак, тени облаков, молнии (двойная вспышка, иногда видимый разряд, гром с задержкой),
 *    лужи — копятся за время дождя и подсыхают после, в лужах круги от капель; брызги на крышах построек;
 *    крупные косые струи «у камеры» (параллакс — ближе, чем ванильный дождь);
 *  - снег: холодная дымка, тени облаков, снежный покров пятнами (копится и тает), крупные близкие хлопья с покачиванием;
 *  - песчаная буря: тёплая мгла, гуще к краям, порывы (мгла «дышит»), быстрые полосы песка, катящиеся клубы пыли;
 *  - споровый шторм: лиловая мгла, светящиеся споры;
 *  - туман: серая дымка, медленно ползущие клочья.
 * Ветер погоды наружу (windX/windY): по нему сносит дым (Puffs) и огонь (DeathFx).
 * Учитывает ванильную настройку «Показывать погоду» и плавное появление/уход погоды (opacity).
 */
final class Atmos{
    /** Снос дыма ветром, мир/тик. */
    static float windX, windY;

    /** Сила погоды (сглаженная) 0..1. */
    static float rain, snow, sand, spore, fog;
    /**
     * Сила песчаной/споровой бури БЕЗ ванильного opacityMultiplier (у бури 0.35, у спор 0.5): им ваниль приглушает свои
     * частицы, а дымка подобрана уже с ним; близкие частицы мода от него становились втрое бледнее (замер стенда).
     */
    static float sandN, sporeN;
    /** Направление ветра погоды (единичное) по видам. */
    static float rainWx, rainWy = -1f, snowWx, snowWy, sandWx = 1f, sandWy, sporeWx, sporeWy, fogWx = 1f, fogWy;
    /** Сколько воды/снега накопилось на земле 0..1. */
    static float wet, cover;

    static final float zHaze = Layer.flyingUnit + 2f;
    static final float zClouds = Layer.flyingUnit + 1.5f;
    static final float zPuddle = Layer.debris - 1f;
    static final float zNear = Layer.weather + 0.5f;
    static final float zBolt = Layer.weather + 1f;
    static final float zFlash = Layer.light + 2f;

    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color c1 = new Color(), c2 = new Color();

    /** Шум луж / снега по клеткам 2×2 (NaN — ещё не считали). */
    static float[] puddleNoise = new float[0], snowNoise = new float[0];
    static int cellsW, cellsH;
    static final int cell = 2;

    // близкие частицы: по видам, координаты внутри периода P (мир), параллакс от камеры
    static final int nearCap = 140;
    static final float P = 480f;
    static final float[] nu = new float[nearCap], nv = new float[nearCap], nspd = new float[nearCap], nsize = new float[nearCap], nphase = new float[nearCap];
    static float sandRun;
    static float rainDx, rainDy, snowDx, snowDy, sandDx, sandDy, sporeDx, sporeDy, blobDx, blobDy, fogDx, fogDy;

    // молния
    static float flashLife = -1f, thunderIn = -1f, thunderVol;
    static float boltX, boltY;
    static long boltSeed;
    static boolean bolt;

    static float amount, dt;

    private Atmos(){}

    static void init(){
        Rand r = new Rand(9137);
        for(int i = 0; i < nearCap; i++){
            nu[i] = r.random(P);
            nv[i] = r.random(P);
            nspd[i] = r.random(0.75f, 1.25f);
            nsize[i] = r.random(1f);
            nphase[i] = r.random(Mathf.PI2);
        }
        Events.on(WorldLoadEvent.class, e -> reset());
        Events.on(ResetEvent.class, e -> reset());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] weather", t);
                amount = 0f;
            }
        });
    }

    static void reset(){
        rain = snow = sand = spore = fog = sandN = sporeN = 0f;
        wet = cover = 0f;
        windX = windY = 0f;
        flashLife = thunderIn = -1f;
        if(Vars.world != null && Vars.world.width() > 0){
            cellsW = Vars.world.width() / cell + 1;
            cellsH = Vars.world.height() / cell + 1;
            puddleNoise = new float[cellsW * cellsH];
            snowNoise = new float[cellsW * cellsH];
            java.util.Arrays.fill(puddleNoise, Float.NaN);
            java.util.Arrays.fill(snowNoise, Float.NaN);
        }else{
            cellsW = cellsH = 0;
            puddleNoise = snowNoise = new float[0];
        }
    }

    // ---------- состояние погоды ----------

    static void read(){
        float tr = 0f, ts = 0f, tsa = 0f, tsp = 0f, tf = 0f, tsaN = 0f, tspN = 0f;
        float wx = 0f, wy = 0f;
        boolean shown = Vars.renderer.drawWeather && Core.settings.getBool("showweather", true);
        if(shown){
            for(WeatherState state : Groups.weather){
                Weather w = state.weather;
                if(w == null) continue;
                float sN = Mathf.clamp(state.opacity * Mathf.clamp(state.intensity) * Vars.renderer.weatherAlpha);
                float s = Mathf.clamp(sN * w.opacityMultiplier);
                if(s <= 0.001f) continue;
                float vx = state.windVector.x, vy = state.windVector.y;
                float len = Mathf.len(vx, vy);
                if(len > 0.001f){
                    vx /= len;
                    vy /= len;
                }
                if(w == Weathers.rain || (w instanceof RainWeather && w != Weathers.snow)){
                    tr = Math.max(tr, s);
                    rainWx = vx; rainWy = vy;
                    wx += vx * s * 0.25f; wy += vy * s * 0.25f;
                }else if(w == Weathers.snow){
                    ts = Math.max(ts, s);
                    snowWx = vx; snowWy = vy;
                    wx += vx * s * 0.3f; wy += vy * s * 0.3f;
                }else if(w == Weathers.sandstorm){
                    tsa = Math.max(tsa, s);
                    tsaN = Math.max(tsaN, sN);
                    sandWx = vx; sandWy = vy;
                    wx += vx * s * 0.6f; wy += vy * s * 0.6f;
                }else if(w == Weathers.sporestorm){
                    tsp = Math.max(tsp, s);
                    tspN = Math.max(tspN, sN);
                    sporeWx = vx; sporeWy = vy;
                    wx += vx * s * 0.4f; wy += vy * s * 0.4f;
                }else if(w == Weathers.fog){
                    tf = Math.max(tf, s);
                    fogWx = vx; fogWy = vy;
                    wx += vx * s * 0.1f; wy += vy * s * 0.1f;
                }
            }
        }
        float k = Math.min(1f, 0.02f * dt);
        rain = Mathf.lerp(rain, tr, k);
        snow = Mathf.lerp(snow, ts, k);
        sand = Mathf.lerp(sand, tsa, k);
        spore = Mathf.lerp(spore, tsp, k);
        sandN = Mathf.lerp(sandN, tsaN, k);
        sporeN = Mathf.lerp(sporeN, tspN, k);
        fog = Mathf.lerp(fog, tf, k);
        windX = Mathf.lerp(windX, wx, k);
        windY = Mathf.lerp(windY, wy, k);

        //лужи: ~25 с ливня до полных, высыхают за ~1 мин; снег копится ~40 с, тает ~1.5 мин
        if(rain > 0.05f) wet = Math.min(1f, wet + rain * dt / 1500f);
        else wet = Math.max(0f, wet - dt / 3600f);
        if(snow > 0.05f) cover = Math.min(1f, cover + snow * dt / 2400f);
        else cover = Math.max(0f, cover - dt / 5400f);
    }

    // ---------- кадр ----------

    static void draw(){
        amount = Puffs.amount(FxSettings.weather);
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        if(amount <= 0f || Vars.state.isMenu()){
            windX = windY = 0f;
            return;
        }
        read();
        if(rain + snow + sand + spore + fog < 0.003f && wet <= 0f && cover <= 0f && flashLife < 0f) return;

        float z = Draw.z();
        Core.camera.bounds(view);
        float k = Math.min(1.5f, amount);

        ground(k);
        haze(k);
        clouds(k);
        near(k);
        lightning(k);

        Draw.reset();
        Draw.blend();
        Draw.z(z);
    }

    // ---------- лужи и снег на земле ----------

    static float noise(float[] cache, int seed, int cx, int cy){
        int i = cy * cellsW + cx;
        float n = cache[i];
        if(n != n){
            //крупные пятна (масштаб ~8 клеток) + мелкая рябь края
            n = Simplex.noise2d(seed, 3, 0.5, 1f / 7f, cx, cy);
            cache[i] = n;
        }
        return n;
    }

    static void ground(float k){
        if(cellsW == 0 || (wet <= 0.01f && cover <= 0.01f)) return;
        float cs = cell * Vars.tilesize;
        int x0 = Math.max(0, (int)(view.x / cs) - 1), y0 = Math.max(0, (int)(view.y / cs) - 1);
        int x1 = Math.min(cellsW - 1, (int)((view.x + view.width) / cs) + 1), y1 = Math.min(cellsH - 1, (int)((view.y + view.height) / cs) + 1);
        int cells = (x1 - x0 + 1) * (y1 - y0 + 1);
        //сильное отдаление: десятки тысяч ячеек — земля не рисуется (её и не разглядеть)
        if(cells > 12000) return;
        boolean detail = cells < 5000;
        TextureRegion soft = Puffs.soft();
        Draw.z(zPuddle);

        //порог: чем дольше дождь, тем больше площадь луж (сначала — низины шума, потом растекаются)
        float pThresh = 1f - 0.42f * wet, sThresh = 1f - 0.75f * cover;
        float rippleBudget = Math.min(6f, rain * k * dt * cells / 120f);

        for(int cy = y0; cy <= y1; cy++){
            for(int cx = x0; cx <= x1; cx++){
                float pl = wet > 0.01f ? noise(puddleNoise, 41, cx, cy) - pThresh : -1f;
                float sl = cover > 0.01f ? noise(snowNoise, 77, cx, cy) - sThresh : -1f;
                if(pl <= 0f && sl <= 0f) continue;
                Tile t = Vars.world.tile(cx * cell, cy * cell);
                if(t == null || t.floor().isLiquid || t.solid() || t.build != null) continue;
                float wx = cx * cs + cs * 0.25f, wy = cy * cs + cs * 0.25f;
                int hash = (cx * 73856093) ^ (cy * 19349663);
                float jx = ((hash & 15) - 7.5f) * 0.4f, jy = ((hash >> 4 & 15) - 7.5f) * 0.4f;
                float sz = cs * (1.7f + (hash >> 8 & 7) * 0.06f);

                if(pl > 0f){
                    float a = Mathf.clamp(pl * 9f) * Math.min(1f, k);
                    //лужа — тёмное мокрое пятно с холодным отливом неба
                    Draw.color(0.12f, 0.15f, 0.21f, 0.44f * a);
                    Draw.rect(soft, wx + jx, wy + jy, sz, sz * 0.85f);
                    if(detail){
                        Draw.color(0.6f, 0.68f, 0.8f, 0.09f * a);
                        Draw.rect(soft, wx + jx - 2f, wy + jy + 2f, sz * 0.55f, sz * 0.4f);
                        //круги от капель — только в лужах
                        if(rippleBudget > 0f && a > 0.3f && rand.chance(Math.min(1f, rippleBudget / Math.max(cells, 1)))){
                            c1.set(0.75f, 0.8f, 0.9f, 1f);
                            Puffs.ripple(wx + jx + rand.range(sz * 0.25f), wy + jy + rand.range(sz * 0.2f), 0.3f, rand.random(2f, 3.6f), c1);
                            Draw.z(zPuddle);
                        }
                    }
                }
                if(sl > 0f){
                    float a = Mathf.clamp(sl * 6f) * Math.min(1f, k);
                    Draw.color(0.93f, 0.96f, 1f, 0.55f * a);
                    Draw.rect(soft, wx - jx, wy - jy, sz * 1.1f, sz * 0.95f);
                }
            }
        }

        //брызги на крышах: ванильные брызги дождя рисуются под постройками, на крыше их нет
        if(rain > 0.05f && dt > 0f){
            int tries = (int)Math.min(6f, rain * k * dt * cells / 150f + rand.random(1f));
            for(int i = 0; i < tries; i++){
                Tile t = Vars.world.tileWorld(view.x + rand.random(view.width), view.y + rand.random(view.height));
                if(t == null || t.build == null) continue;
                c1.set(0.75f, 0.82f, 0.95f, 1f);
                float x = t.worldx() + rand.range(3f), y = t.worldy() + rand.range(3f);
                for(int d = 0; d < 2; d++) Puffs.drop(x, y, rand.random(360f), rand.random(0.1f, 0.3f), rand.random(0.4f, 0.8f), c1);
            }
        }
    }

    // ---------- мгла ----------

    static void haze(float k){
        float cx = Core.camera.position.x, cy = Core.camera.position.y;
        float w = view.width + 4f, h = view.height + 4f;
        float diag = Mathf.len(w, h) / 2f + 2f;
        Draw.z(zHaze);
        if(rain > 0.003f){
            //пасмурно: холодный полумрак, по краям гуще
            Draw.color(0.05f, 0.07f, 0.12f, 0.22f * rain * k);
            Fill.rect(cx, cy, w, h);
            c1.set(0.05f, 0.07f, 0.12f, 0f);
            c2.set(0.05f, 0.07f, 0.12f, 0.18f * rain * k);
            Fill.light(cx, cy, 40, diag, c1, c2);
        }
        if(snow > 0.003f){
            Draw.color(0.82f, 0.88f, 0.96f, 0.1f * snow * k);
            Fill.rect(cx, cy, w, h);
            c1.set(0.85f, 0.9f, 1f, 0f);
            c2.set(0.85f, 0.9f, 1f, 0.16f * snow * k);
            Fill.light(cx, cy, 40, diag, c1, c2);
        }
        if(sand > 0.003f){
            float gust = gust();
            Draw.color(0.7f, 0.5f, 0.28f, 0.2f * sand * gust * k);
            Fill.rect(cx, cy, w, h);
            c1.set(0.72f, 0.52f, 0.3f, 0.02f);
            c2.set(0.72f, 0.52f, 0.3f, 0.32f * sand * gust * k);
            Fill.light(cx, cy, 40, diag, c1, c2);
        }
        if(spore > 0.003f){
            Draw.color(0.3f, 0.16f, 0.42f, 0.15f * spore * k);
            Fill.rect(cx, cy, w, h);
            c1.set(0.35f, 0.18f, 0.5f, 0f);
            c2.set(0.35f, 0.18f, 0.5f, 0.2f * spore * k);
            Fill.light(cx, cy, 40, diag, c1, c2);
        }
        if(fog > 0.003f){
            Draw.color(0.6f, 0.62f, 0.66f, 0.18f * fog * k);
            Fill.rect(cx, cy, w, h);
            c1.set(0.62f, 0.64f, 0.68f, 0.05f);
            c2.set(0.62f, 0.64f, 0.68f, 0.3f * fog * k);
            Fill.light(cx, cy, 40, diag, c1, c2);
        }
    }

    /** Порывы песчаной бури: медленный шум 0.55…1.15. */
    static float gust(){
        return 0.55f + 0.6f * Simplex.noise2d(5, 2, 0.5, 1.0, Time.time * 0.004, 0.0);
    }

    // ---------- облака, клубы, клочья тумана (большие мягкие пятна, привязаны к миру, ползут по ветру) ----------

    static void clouds(float k){
        TextureRegion soft = Puffs.soft();
        float overcast = Math.max(rain, snow * 0.7f);
        if(dt > 0f){
            float wx = rain >= snow ? rainWx : snowWx, wy = rain >= snow ? rainWy : snowWy;
            blobDx += (wx * 0.35f + 0.15f) * dt;
            blobDy += (wy * 0.35f + 0.05f) * dt;
            float g = gust();
            sandDx += sandWx * 1.6f * g * dt;
            sandDy += sandWy * 1.6f * g * dt;
            fogDx += (fogWx * 0.25f + 0.1f) * dt;
            fogDy += fogWy * 0.25f * dt;
        }
        Draw.z(zClouds);
        if(overcast > 0.01f){
            //тени облаков: тёмные медленные пятна на всём
            for(int i = 0; i < 10; i++){
                float s = 260f + nsize[i] * 260f;
                tiled(soft, nu[i] * 2f + blobDx * nspd[i], nv[i] * 2f + blobDy * nspd[i], P * 2f, s, s * 0.7f, 0f, 0.02f, 0.03f, 0.05f, 0.16f * overcast * k);
            }
        }
        if(sand > 0.01f){
            float g = gust();
            for(int i = 10; i < 22; i++){
                float s = 120f + nsize[i] * 160f;
                tiled(soft, nu[i] + sandDx * nspd[i], nv[i] + sandDy * nspd[i], P, s, s * 0.75f, 0f, 0.72f, 0.54f, 0.32f, 0.14f * sand * g * k);
            }
        }
        if(fog > 0.01f){
            for(int i = 22; i < 34; i++){
                float s = 150f + nsize[i] * 150f;
                tiled(soft, nu[i] + fogDx * nspd[i], nv[i] + fogDy * nspd[i], P, s, s * 0.65f, 0f, 0.66f, 0.68f, 0.72f, 0.16f * fog * k);
            }
        }
    }

    /** Нарисовать пятно с периодом period во все копии, попадающие в кадр (узор повторяется, но частицы случайные — не видно). */
    static void tiled(TextureRegion region, float ax, float ay, float period, float w, float h, float rot, float r, float g, float b, float a){
        if(a <= 0.002f) return;
        Draw.color(r, g, b, a);
        float ext = Math.max(w, h) / 2f;
        float sx = view.x - ext + mod(ax - (view.x - ext), period);
        float sy = view.y - ext + mod(ay - (view.y - ext), period);
        for(float x = sx; x < view.x + view.width + ext; x += period){
            for(float y = sy; y < view.y + view.height + ext; y += period){
                Draw.rect(region, x, y, w, h, rot);
            }
        }
    }

    static float mod(float v, float m){
        float r = v % m;
        return r < 0f ? r + m : r;
    }

    // ---------- близкие частицы (параллакс: «ближе к камере», чем ванильная погода) ----------

    static void near(float k){
        float camX = Core.camera.position.x, camY = Core.camera.position.y;
        //сдвиг против камеры на четверть — частицы кажутся ближе
        float px = -camX * 0.25f, py = -camY * 0.25f;
        TextureRegion soft = Puffs.soft();
        Draw.z(zNear);

        if(rain > 0.01f){
            float vx = 1.2f + rainWx * 2.5f, vy = -9f;
            if(dt > 0f){
                rainDx += vx * dt;
                rainDy += vy * dt;
            }
            float len = Mathf.len(vx, vy);
            float nx = vx / len, ny = vy / len;
            int n = Math.round(60 * rain * Math.min(k, 1.2f));
            Lines.stroke(0.8f);
            for(int i = 0; i < n; i++){
                float l = 14f + nsize[i] * 12f;
                float ax = nu[i] + rainDx * nspd[i] + px, ay = nv[i] + rainDy * nspd[i] + py;
                Draw.color(0.72f, 0.8f, 0.92f, 0.28f * rain * k);
                forCopies(ax, ay, l, i, 0, nx * l, ny * l);
            }
        }
        if(snow > 0.01f){
            if(dt > 0f){
                snowDx += (snowWx * 0.9f + 0.1f) * dt;
                snowDy += (-0.9f + snowWy * 0.3f) * dt;
            }
            int n = Math.round(110 * snow * Math.min(k, 1.2f));
            for(int i = 0; i < n; i++){
                float sway = Mathf.sin(Time.time / 38f + nphase[i]) * 6f;
                float s = 2.2f + nsize[i] * 2.4f;
                float ax = nu[i] + snowDx * nspd[i] + px + sway, ay = nv[i] + snowDy * nspd[i] + py;
                Draw.color(0.96f, 0.98f, 1f, 0.75f * snow * k);
                forCopies(ax, ay, s, i, 1, s, 0f);
            }
        }
        if(sand > 0.01f){
            float g = gust();
            float sp = 6f + g * 3f;
            float vx = sandWx * sp, vy = sandWy * sp - 0.3f;
            if(dt > 0f) sandRun += sp * dt;
            float len = Math.max(0.01f, Mathf.len(vx, vy));
            float nx = vx / len, ny = vy / len;
            int n = Math.round(120 * sandN * Math.min(k, 1.2f));
            //у песка — свой «пробег» (быстрый), отдельно от клубов; копится по кадрам, чтобы порывы не дёргали полосы
            float run = sandRun;
            for(int i = 0; i < n; i++){
                float l = 12f + nsize[i] * 18f;
                float ax = nu[i] + nx * run * nspd[i] + px, ay = nv[i] + ny * run * nspd[i] + py;
                //светлее мглы и толще: тонкие тусклые полосы цвета песка тонули в тёплой дымке (замер стенда)
                Lines.stroke(0.9f + nsize[i] * 0.7f);
                Draw.color(0.97f, 0.86f, 0.64f, Math.min(1f, 0.45f * sandN * (0.5f + g * 0.6f) * k));
                forCopies(ax, ay, l, i, 0, nx * l, ny * l);
            }
        }
        if(spore > 0.01f){
            if(dt > 0f){
                sporeDx += (sporeWx * 0.5f + 0.1f) * dt;
                sporeDy += (sporeWy * 0.5f + 0.15f) * dt;
            }
            int n = Math.round(70 * sporeN * Math.min(k, 1.2f));
            Draw.blend(Blending.additive);
            //ночью слой near (weather+0.5) ниже ванильной темноты (light) — она гасила споры на 80 %; светящимся место над ней
            float zTop = Vars.state.rules.lighting ? Layer.light + 1f : zNear;
            for(int i = 0; i < n; i++){
                float sway = Mathf.sin(Time.time / 50f + nphase[i]) * 8f;
                float tw = 0.55f + 0.45f * Mathf.sin(Time.time / 14f + nphase[i] * 3f);
                float s = 2.6f + nsize[i] * 2.6f;
                float ax = nu[i] + sporeDx * nspd[i] + px + sway, ay = nv[i] + sporeDy * nspd[i] + py;
                //половина — в слое свечения PostFx (bloom), половина — поверх всего
                Draw.z((i & 1) == 0 ? Puffs.zGlow : zTop);
                //ореол + яркое ядро: одно мягкое пятно на тёмной лиловой мгле почти терялось (замер стенда)
                Draw.color(0.78f, 0.55f, 1f, 0.45f * sporeN * tw * k);
                forCopies(ax, ay, s * 2.6f, i, 1, s * 2.6f, 0f);
                Draw.color(0.95f, 0.85f, 1f, 0.8f * sporeN * tw * k);
                forCopies(ax, ay, s * 0.8f, i, 1, s * 0.8f, 0f);
            }
            Draw.blend();
        }
    }

    /** Частица i с якорем (ax, ay) во всех копиях периода P в кадре. mode 0 — штрих (dx, dy), 1 — мягкая точка размера dx. */
    static void forCopies(float ax, float ay, float ext, int i, int mode, float dx, float dy){
        float sx = view.x - ext + mod(ax - (view.x - ext), P);
        float sy = view.y - ext + mod(ay - (view.y - ext), P);
        TextureRegion soft = mode == 1 ? Puffs.soft() : null;
        for(float x = sx; x < view.x + view.width + ext; x += P){
            for(float y = sy; y < view.y + view.height + ext; y += P){
                if(mode == 0) Lines.line(x, y, x + dx, y + dy);
                else Draw.rect(soft, x, y, dx, dx);
            }
        }
    }

    // ---------- молния ----------

    static void lightning(float k){
        if(dt > 0f){
            //удар: только в сильный дождь, в среднем раз в ~15–25 с
            if(flashLife < 0f && rain > 0.3f && rand.chance(0.0009f * rain * Math.min(k, 1f) * dt)){
                flashLife = 0f;
                bolt = rand.chance(0.5f);
                boltX = view.x + view.width * rand.random(0.15f, 0.85f);
                boltY = view.y + view.height * rand.random(0.15f, 0.7f);
                boltSeed = rand.nextLong();
                //гром — с задержкой, как от удара в нескольких километрах; ближе (виден разряд) — раньше и громче
                thunderIn = bolt ? rand.random(15f, 45f) : rand.random(60f, 150f);
                thunderVol = (bolt ? 0.55f : 0.3f) * rain;
            }
            if(flashLife >= 0f){
                flashLife += dt;
                if(flashLife > 45f) flashLife = -1f;
            }
            if(thunderIn >= 0f){
                thunderIn -= dt;
                if(thunderIn < 0f){
                    //звука грома в игре нет: глухой взрыв, сильно пониженный, вдали
                    Sounds.explosionDull.play(Math.min(1f, thunderVol), rand.random(0.35f, 0.5f), rand.range(0.4f));
                }
            }
        }
        if(flashLife < 0f) return;

        float t = flashLife;
        //двойная вспышка: вспышка — провал — вторая — медленное затухание
        float f = t < 3f ? 1f : t < 6f ? 0.25f : t < 10f ? 0.8f : 0.8f * Mathf.clamp(1f - (t - 10f) / 35f);
        f *= f;
        boolean night = Vars.state.rules.lighting;
        float cx = Core.camera.position.x, cy = Core.camera.position.y;

        Draw.blend(Blending.additive);
        Draw.z(zFlash);
        Draw.color(0.7f, 0.78f, 1f, (night ? 0.5f : 0.3f) * f * Math.min(k, 1f));
        Fill.rect(cx, cy, view.width + 4f, view.height + 4f);

        if(bolt && t < 14f){
            //видимый разряд: ломаная сверху кадра в точку удара + пара отростков
            Rand r = rand;
            long keep = r.nextLong();
            r.setSeed(boltSeed);
            Draw.z(zBolt);
            float alpha = t < 3f ? 1f : t < 6f ? 0.35f : t < 10f ? 0.9f : Mathf.clamp(1f - (t - 10f) / 4f);
            float sx = boltX + r.range(view.width * 0.15f), sy = view.y + view.height + 20f;
            boltLine(r, sx, sy, boltX, boltY, 12, 2.6f, alpha);
            for(int b = 0; b < 2; b++){
                float tt = r.random(0.3f, 0.7f);
                float bx = Mathf.lerp(sx, boltX, tt), by = Mathf.lerp(sy, boltY, tt);
                boltLine(r, bx, by, bx + r.range(60f), by - r.random(40f, 90f), 5, 1.4f, alpha * 0.7f);
            }
            r.setSeed(keep);
            if(night) Drawf.light(boltX, boltY, 160f, c1.set(0.7f, 0.8f, 1f, 1f), 0.9f * alpha);
            //точка удара: вспышка на земле
            Draw.z(Puffs.zGlow);
            Draw.color(0.75f, 0.85f, 1f, 0.7f * alpha);
            Draw.rect(Puffs.soft(), boltX, boltY, 40f, 40f);
        }
        Draw.blend();
    }

    static void boltLine(Rand r, float ax, float ay, float bx, float by, int segs, float width, float alpha){
        float len = Mathf.dst(ax, ay, bx, by);
        float nx = -(by - ay) / Math.max(len, 0.01f), ny = (bx - ax) / Math.max(len, 0.01f);
        float px = ax, py = ay;
        for(int s = 1; s <= segs; s++){
            float tt = s / (float)segs;
            float off = s == segs ? 0f : r.range(len * 0.06f);
            float qx = Mathf.lerp(ax, bx, tt) + nx * off, qy = Mathf.lerp(ay, by, tt) + ny * off;
            Draw.color(0.55f, 0.68f, 1f, 0.5f * alpha);
            Lines.stroke(width * 2.2f);
            Lines.line(px, py, qx, qy);
            Draw.color(1f, 1f, 1f, alpha);
            Lines.stroke(width * 0.7f);
            Lines.line(px, py, qx, qy);
            px = qx;
            py = qy;
        }
    }
}
