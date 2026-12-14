package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.scene.ui.layout.Scl;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.graphics.Layer;

/**
 * «Высота» над картой: псевдо-3D для того, что поднимается в воздух (дым реакторов и пожаров, капсулы пусковых площадок и их шлейф).
 *
 * Камера Mindustry смотрит строго сверху и ортографически — высоты у неё нет. Здесь её приделываем: считаем, что камера
 * висит над центром экрана на высоте camH, и точку (x, y) на высоте h проецируем перспективой:
 *   экран = центр + (x,y − центр) · camH / (camH − h),  масштаб = camH / (camH − h).
 * Отсюда и параллакс: высокие предметы «отъезжают» от центра экрана и растут, а при сдвиге камеры смещаются быстрее
 * земли под ними; столб дыма в стороне от центра виден сбоку — наклонён наружу, как высотка на фото с дрона.
 * camH привязана к высоте кадра при СТАНДАРТНОМ зуме (зависит от экрана — на телефоне картина та же), но не от текущего
 * зума: приближение и отдаление просто увеличивают картинку целиком, земля, дым и капсулы вместе. Раньше camH шла за зумом —
 * капсулы (их путь задан в долях camH) на каждом шаге зума переезжали по миру и дёргались, шлейф рвался (замечено в игре).
 * Выше KMAX·camH не проецируем: предмет «пролетел мимо камеры», его гасит вызывающий.
 *
 * Частицы дыма здесь трёхмерные (x, y, h), их рисуем каждую в своей проекции: низкие — под авиацией,
 * высокие (выше lowH) — над ней, как и сама капсула (ваниль рисует её на weather−1).
 */
final class Sky{
    /** Высота камеры в долях видимой высоты кадра (при стандартном зуме): меньше — сильнее перспектива. Подобрано по кадрам стенда. */
    static final float persp = 1.5f;
    /** Дальше этой доли высоты камеры не проецируем (масштаб ×5). */
    static final float kMax = 0.8f;
    /** Ниже этой высоты дым считаем «приземным»: рисуем под авиацией. */
    static final float lowH = 22f;

    static final float zLow = Layer.effect + 0.5f;
    static final float zHigh = Layer.weather - 1.6f;
    /** Только что родившийся пожарный дым — под язычками пламени (и ниже захвата свечения PostFx: внутри него тёмное бледнеет). */
    static final float zUnderFire = Layer.bullet - 0.1f;
    /**
     * Наклон пожарного столба: сколько карты «вбок и вверх» уходит на единицу высоты. Одна перспектива у центра экрана
     * поднимает клубы прямо в камеру, и дым лежал на источнике шаром — а так читается столб.
     */
    static final float leanX = 0.3f, leanY = 0.7f;
    static final float zGlowLow = Layer.bullet + 0.45f;
    static final float zGlowHigh = Layer.weather - 1.3f;

    static float cx, cy, camH = 400f;
    /** Верховой ветерок: есть всегда, даже без погоды; медленно меняет направление (минуты). Дует тем сильнее,
     *  чем выше клуб: у земли дым стоит, наверху столб изгибается в шлейф по ветру, а не копится шапкой. */
    static float breezeX, breezeY;
    static final float breezeSpeed = 0.2f, breezeTop = 90f;
    /** Результат project(). */
    static float px, py;

    /** Размер кольца клубов — настройка «Лимит клубов дыма» (sfx-sky-limit), меняется на лету (resize). На запуске 200%
     *  капсула оставляет ~250 клубов: 8 площадок разом — ~1600, плюс дым реакторов. Кольцо общее: переполнилось — новые
     *  клубы занимают места самых старых. */
    static int cap;
    static P[] ring;
    static int head, alive;
    static final int SMOKE = 0, EMBER = 1, SOOT = 2;
    /** Отдельное кольцо пожаров (дым, искры, споры), 2/5 общего: как бы долго ни горело, шлейфы капсул и дым реакторов не затираются. */
    static P[] fireRing;
    static int fireHead, fireAlive;
    static final Rand rand = new Rand();
    static final Rect view = new Rect();

    static final class P{
        boolean active;
        int kind;
        float x, y, h, vx, vy, vh, drag, dragH;
        float r0, r1, life, lifetime, rot, spin;
        float r, g, b, a;
        /** SOOT: подсветка огнём снизу (пока клуб молодой) и вариант картинки. */
        float warm;
        int tex;
        /** Доля наклона столба (leanX/leanY), 0 — только перспектива. */
        float lean;
    }

    private Sky(){}

    static void init(){
        resize(FxSettings.skyLimit());
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] sky", t);
                clear();
            }
        });
    }

    /** Новый размер кольца: живые клубы переезжают (не влезли — выкидываются самые старые), остальное — пустые. */
    static void resize(int n){
        P[] old = ring;
        P[] r = new P[n];
        int k = 0;
        if(old != null){
            int len = old.length, live = 0;
            for(int i = 0; i < len; i++) if(old[i].active) live++;
            int skip = Math.max(0, live - n);
            //от самого старого (head — следующий на замену) к самому свежему
            for(int i = 0; i < len; i++){
                P p = old[(head + i) % len];
                if(!p.active) continue;
                if(skip > 0){
                    skip--;
                    continue;
                }
                r[k++] = p;
            }
        }
        int act = k;
        //пустые клубы старого кольца — в дело (ползунок тянут шагами по 500: без этого каждый шаг — тысячи новых объектов)
        if(old != null) for(int i = 0; i < old.length && k < n; i++) if(!old[i].active) r[k++] = old[i];
        for(int i = k; i < n; i++) r[i] = new P();
        ring = r;
        cap = n;
        alive = act;
        head = act % n;
        //пожарный дым живёт секунды — проще начать кольцо заново, чем переносить
        fireRing = new P[Math.max(600, n * 2 / 5)];
        for(int i = 0; i < fireRing.length; i++) fireRing[i] = new P();
        fireHead = fireAlive = 0;
    }

    /**
     * Во сколько раз реже сыпать клубы шлейфа, когда кольцо почти полно: до 70% — как есть, к 100% — вчетверо реже.
     * Без этого при переполнении (много площадок разом) новые клубы затирают те, что ещё только проявляются (проявление —
     * первая десятая жизни), и шлейфы пропадают целиком. Реже — шлейф тоньше, но живёт свою жизнь до конца.
     */
    static float sparse(){
        float f = alive / (float)cap;
        return f < 0.7f ? 1f : 1f + Math.min(1f, (f - 0.7f) / 0.3f) * 3f;
    }

    static void clear(){
        for(P p : ring) p.active = false;
        for(P p : fireRing) p.active = false;
        alive = fireAlive = 0;
    }

    /** Камеру этого кадра — до любых project(). Дёшево, зовут все, кто рисует «в высоте». */
    static void frame(){
        cx = Core.camera.position.x;
        cy = Core.camera.position.y;
        //Renderer: camera.height = graphics.height / camerascale, стандартный зум targetscale = Scl.scl(4)
        camH = Math.max(Core.graphics.getHeight(), 1) / Scl.scl(4f) * persp;
        float a = 50f + 35f * Mathf.sin(arc.util.Time.globalTime / 4200f);
        breezeX = Mathf.cosDeg(a) * breezeSpeed;
        breezeY = Mathf.sinDeg(a) * breezeSpeed;
    }

    /** Проекция точки на высоте h: пишет px/py, возвращает масштаб. */
    static float project(float x, float y, float h){
        float k = Mathf.clamp(h / camH, 0f, kMax);
        float s = 1f / (1f - k);
        px = cx + (x - cx) * s;
        py = cy + (y - cy) * s;
        return s;
    }

    /** Доля высоты камеры (0 у земли, kMax — «у объектива»). */
    static float depth(float h){
        return Mathf.clamp(h / camH, 0f, kMax);
    }

    static P obtain(int kind, float x, float y, float h, float lifetime){
        P p = ring[head];
        head = (head + 1) % cap;
        if(!p.active) alive++;
        return start(p, kind, x, y, h, lifetime);
    }

    /** То же из кольца пожаров. */
    static P obtainFire(int kind, float x, float y, float h, float lifetime){
        P p = fireRing[fireHead];
        fireHead = (fireHead + 1) % fireRing.length;
        if(!p.active) fireAlive++;
        return start(p, kind, x, y, h, lifetime);
    }

    static P start(P p, int kind, float x, float y, float h, float lifetime){
        p.active = true;
        p.kind = kind;
        p.warm = 0f;
        p.lean = 0f;
        p.x = x;
        p.y = y;
        p.h = h;
        p.vx = p.vy = p.vh = 0f;
        p.drag = 0.02f;
        p.dragH = 0.01f;
        p.life = 0f;
        p.lifetime = lifetime;
        p.rot = rand.random(360f);
        p.spin = rand.range(0.4f);
        p.r0 = p.r1 = 1f;
        return p;
    }

    static P smoke(float x, float y, float h, float lifetime, float r0, float r1, float grey, float alpha){
        P p = obtain(SMOKE, x, y, h, lifetime);
        p.r0 = r0;
        p.r1 = r1;
        p.r = grey;
        p.g = grey * 0.98f;
        p.b = grey * 0.96f;
        p.a = alpha;
        return p;
    }

    static P ember(float x, float y, float h, float lifetime, float r0, float r1, float r, float g, float b, float a){
        return glow(obtain(EMBER, x, y, h, lifetime), r0, r1, r, g, b, a);
    }

    static P fireEmber(float x, float y, float h, float lifetime, float r0, float r1, float r, float g, float b, float a){
        return glow(obtainFire(EMBER, x, y, h, lifetime), r0, r1, r, g, b, a);
    }

    static P glow(P p, float r0, float r1, float r, float g, float b, float a){
        p.r0 = r0;
        p.r1 = r1;
        p.r = r;
        p.g = g;
        p.b = b;
        p.a = a;
        return p;
    }

    /** Клуб пожарного дыма (комковатый, в кольце пожаров). Цвет, альфу и скорости задаёт вызывающий. */
    static P soot(float x, float y, float h, float lifetime, float r0, float r1){
        P p = obtainFire(SOOT, x, y, h, lifetime);
        p.r0 = r0;
        p.r1 = r1;
        //почти не крутится: освещённый бок должен смотреть к солнцу
        p.rot = rand.range(30f);
        p.spin = rand.range(0.08f);
        p.tex = rand.random(3);
        p.lean = 1f;
        return p;
    }

    /** Шаг клуба; false — отжил. */
    static boolean update(P p, float dt){
        float drag = Math.max(0f, 1f - p.drag * dt);
        p.vx *= drag;
        p.vy *= drag;
        p.vh *= Math.max(0f, 1f - p.dragH * dt);
        //ветер погоды (Atmos) сносит дым, тем сильнее, чем дольше он в воздухе и чем выше
        float w = Math.min(1f, p.life / 40f) * (1f + Math.min(p.h, 120f) / 120f);
        float hb = Math.min(p.h, breezeTop) / breezeTop;
        p.x += (p.vx + Atmos.windX * w + breezeX * hb) * dt;
        p.y += (p.vy + Atmos.windY * w + breezeY * hb) * dt;
        p.h = Math.max(0f, p.h + p.vh * dt);
        p.rot += p.spin * dt;
        p.life += dt;
        if(p.life >= p.lifetime) p.active = false;
        return p.active;
    }

    static void draw(){
        int lim = FxSettings.skyLimit();
        if(lim != cap) resize(lim);
        if((alive <= 0 && fireAlive <= 0) || Vars.state.isMenu()) return;
        float dt = Vars.state.isPaused() ? 0f : Time.delta;
        boolean show = FxSettings.on();
        frame();
        float z = Draw.z();
        Core.camera.bounds(view);
        TextureRegion soft = Puffs.soft();

        for(int i = 0; i < cap; i++){
            P p = ring[i];
            if(!p.active) continue;
            if(dt > 0f && !update(p, dt)) alive--;
            else if(show) draw(p, soft);
        }
        for(P p : fireRing){
            if(!p.active) continue;
            if(dt > 0f && !update(p, dt)) fireAlive--;
            else if(show) draw(p, soft);
        }

        Draw.reset();
        Draw.z(z);
    }

    static void draw(P p, TextureRegion soft){
        float fin = Mathf.clamp(p.life / p.lifetime), fout = 1f - fin;
        float tilt = p.lean * Math.max(0f, p.h - 3f);
        float s = project(p.x + tilt * leanX, p.y + tilt * leanY, p.h);
        float sx = px, sy = py;
        float rad = Mathf.lerp(p.r0, p.r1, 1f - fout * fout) * s;
        if(sx + rad < view.x || sx - rad > view.x + view.width || sy + rad < view.y || sy - rad > view.y + view.height) return;

        if(p.kind == SMOKE){
            //быстро появиться, долго таять; у камеры («пролетел мимо») — растворяется
            float alpha = p.a * Mathf.clamp(fin * 10f) * fout * Mathf.clamp((kMax - depth(p.h)) * 6f);
            if(alpha <= 0.004f) return;
            Draw.z(p.h < lowH ? zLow : zHigh);
            //тёмная подложка со сдвигом от солнца (вниз-влево, как тени юнитов): клуб читается объёмным
            Draw.color(p.r * 0.55f, p.g * 0.53f, p.b * 0.52f, alpha * 0.55f);
            Draw.rect(soft, sx - rad * 0.12f, sy - rad * 0.2f, rad * 2f, rad * 1.9f, p.rot);
            Draw.color(p.r, p.g, p.b, alpha);
            Draw.rect(soft, sx, sy, rad * 2f, rad * 2f, p.rot);
        }else if(p.kind == SOOT){
            //густой дым держится почти до конца и тает в последней трети
            float alpha = p.a * Mathf.clamp(fin * 6f) * Mathf.clamp(fout * 1.6f) * Mathf.clamp((kMax - depth(p.h)) * 6f);
            if(alpha <= 0.004f) return;
            float w = p.warm * Mathf.clamp(1f - fin * 3.5f) * 0.7f;
            Draw.z(p.h < 9f ? zUnderFire : p.h < lowH ? zLow : zHigh);
            Draw.color(Mathf.lerp(p.r, 1f, w), Mathf.lerp(p.g, 0.42f, w), Mathf.lerp(p.b, 0.12f, w), alpha);
            Draw.rect(FireSmoke.tex(p.tex), sx, sy, rad * 2.2f, rad * 2.2f, p.rot);
        }else{
            float alpha = p.a * fout;
            //высокие искры в воду общим сдвигом не отражаем (см. Reflections.noReflect); низкие — честно, как пули
            if(p.h >= lowH) Reflections.noReflect(sx, sy, rad * 1.4f + 6f, Mathf.clamp(alpha * 3f));
            Draw.z(p.h < lowH ? zGlowLow : zGlowHigh);
            Draw.blend(Blending.additive);
            Draw.color(p.r, p.g * (0.6f + 0.4f * fout), p.b, alpha);
            Draw.rect(soft, sx, sy, rad * 2f, rad * 2f);
            Draw.blend();
        }
    }
}
