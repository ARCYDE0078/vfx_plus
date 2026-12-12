package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.TextureRegion;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.FloatSeq;
import arc.struct.IntFloatMap;
import arc.struct.IntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Time;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.entities.bullet.ArtilleryBulletType;
import mindustry.entities.effect.MultiEffect;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Bullet;
import mindustry.gen.Drawc;
import mindustry.gen.EffectState;
import mindustry.gen.Groups;
import mindustry.graphics.Trail;

import java.lang.reflect.Field;

/**
 * Снаряды «навесом» в отражениях (0.6.0, отзыв: «всем турелям и юнитам, которые стреляют навесом, сделать, чтоб отражение
 * соответствовало им»). Это все наследники ArtilleryBulletType: ripple, hail, fortress, bryde, scepter-подобные модовые…
 *
 * Ваниль рисует такой снаряд в его точке над землёй, а высоту только изображает размером (растёт к середине пути).
 * Общий сдвиг отражений клал отражение прямо под снаряд, как будто тот скользит по воде. Теперь высоту считаем:
 * парабола по доле пути, вершина — 1/6 дальности (честные 45° дают 1/4, но тогда отражение у ripple уходит на 11 клеток
 * вниз и теряет связь со снарядом), не выше {@link #maxH}. Отражение уходит вниз
 * на общий сдвиг + высоту·{@link #drop}: от отражения ствола отходит, к цели возвращается и встречается со снарядом
 * в точке падения.
 *
 * Общее отражение самого снаряда (он попадает в буфер свечения) гасим маской «неба» (Reflections.noReflect),
 * вместо него — свой зеркальный спрайт той же формы и цвета (как BasicBulletType.draw); ночью его подсвечивает
 * тёплое пятно в проходе света.
 *
 * След из кружков (Fx.artilleryTrail — ripple, hail, fortress…) — отдельные эффекты, оставленные в точках пути;
 * каждый живёт 50 тиков и переживает снаряд. Общий сдвиг клал их отражения прямой строчкой (отзыв на 0.6.1:
 * «нет, не по дуге» — тогда дугой сделали только ленту). Теперь у каждого такого эффекта при первой встрече
 * запоминаем высоту снаряда, который его оставил, и до конца жизни отражаем на этой высоте.
 *
 * След-лента (Trail: trailLength > 0 — ripple на кремнии, артиллерия юнитов и модов) ваниль рисует по земле под путём
 * снаряда, и общий сдвиг клал её отражение прямой полосой, а отражение самого снаряда шло дугой (отзыв: «след снаряда
 * летит прямо, а не по траектории»). Теперь каждая точка ленты отражается на той высоте, где снаряд в ней был, а общее
 * отражение ленты гасится маской вдоль неё. После падения ваниль оставляет копию ленты гаснуть ещё ~0.6 с
 * (Fx.trailFade): её находим среди эффектов по точке падения и отражаем так же, иначе дуга в момент падения
 * «распрямлялась» бы.
 */
final class Lobs{
    /** Отражение ниже снаряда на высоту·drop (физически зеркало даёт 2·h, умноженное на наклон камеры ~0.5). */
    static final float drop = 1f;
    static final float maxH = 60f;
    static final Rect view = new Rect();
    static final Cons<Bullet> each = Lobs::bullet;
    static final Color tmp = new Color();
    static boolean broken, trailBroken;

    /** Дуга снаряда со следом-лентой: по ней считаем высоту любой точки ленты (и после падения — у её копии). */
    static final class Arc{
        int id;
        float x, y, fin, len, lifetime, top, width, color;
        long frame;
        Trail trail;
        EffectState fade;
    }
    /** Живые снаряды со следом (id пули → дуга), снаряды, пропавшие в этом кадре, и гаснущие копии лент. */
    static final IntMap<Arc> live = new IntMap<>();
    static final Seq<Arc> gone = new Seq<>(false, 16, Arc.class);
    static final ObjectMap<Trail, Arc> fades = new ObjectMap<>();

    /** Кто в этом и прошлом кадре оставляет кружки следа: x, y, высота, допуск (по 4 числа) — и каким эффектом. */
    static FloatSeq emit = new FloatSeq(64), emitPrev = new FloatSeq(64);
    static Seq<Effect> emitFx = new Seq<>(false, 16, Effect.class), emitFxPrev = new Seq<>(false, 16, Effect.class);
    /** Кружки следа (эффекты): id → высота дуги в миг появления; второе поле — те, что дожили до этого кадра. */
    static IntFloatMap dots = new IntFloatMap(), dotsNext = new IntFloatMap();
    static final Cons<Drawc> eachDot = Lobs::dot;
    static TextureRegion circle;
    static float[] pts = new float[96];
    static Field pointsField;
    static long frame;

    private Lobs(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            if(broken) return;
            try{
                draw();
            }catch(Throwable t){
                Log.err("[VFX+] lob reflections failed, disabled for this session", t);
                broken = true;
            }
        });
    }

    static void clear(){
        live.clear();
        gone.clear();
        fades.clear();
        emit.clear();
        emitPrev.clear();
        emitFx.clear();
        emitFxPrev.clear();
        dots.clear();
        dotsNext.clear();
    }

    static void draw(){
        if(!Reflections.active()){
            if(live.size > 0 || fades.size > 0 || dots.size > 0 || emit.size > 0) clear();
            return;
        }
        frame = Core.graphics.getFrameId();
        gone.clear();
        FloatSeq e = emitPrev;
        emitPrev = emit;
        emit = e;
        Seq<Effect> ef = emitFxPrev;
        emitFxPrev = emitFx;
        emitFx = ef;
        emit.clear();
        emitFx.clear();
        Core.camera.bounds(view);
        //отражение лежит НИЖЕ снаряда (до сдвиг + maxH·drop) — берём и снаряды выше кадра
        Groups.bullet.intersect(view.x - 24f, view.y - 24f, view.width + 48f, view.height + 48f + Reflections.shift + maxH * drop, each);
        if(emit.size > 0 || emitPrev.size > 0 || dots.size > 0) dotTrails();
        if(!trailBroken && (live.size > 0 || fades.size > 0)){
            try{
                trails();
            }catch(Throwable t){
                Log.err("[VFX+] lob trail reflections failed, disabled for this session", t);
                trailBroken = true;
                clear();
            }
        }
    }

    /** Снаряды со следом, пропавшие в этом кадре, → их гаснущие копии лент; гаснущие ленты — в отражение. */
    static void trails() throws Exception{
        for(IntMap.Entry<Arc> e : live.entries()){
            if(e.value.frame != frame) gone.add(e.value);
        }
        for(int i = 0; i < gone.size; i++){
            Arc a = gone.items[i];
            //под тем же id уже может жить новая пуля из пула — её не трогаем
            if(live.get(a.id) == a) live.remove(a.id);
        }
        //копия ленты появляется в момент удаления пули (BulletType.removed → Fx.trailFade) в точке, где пуля была
        //в последнем апдейте: от нашей последней записи — не дальше шага пули
        if(gone.size > 0){
            Groups.draw.each(d -> {
                //эффекты тоже из пула: проверяем, что это всё ещё гаснущая лента и что её ещё не взяли
                if(!(d instanceof EffectState es) || es.effect != Fx.trailFade || !(es.data instanceof Trail tr) || fades.containsKey(tr)) return;
                for(int i = 0; i < gone.size; i++){
                    Arc a = gone.items[i];
                    if(a == null || a.fade != null) continue;
                    float step = a.len / Math.max(a.lifetime, 1f) * Math.max(Time.delta, 1f) * 2f + 2f;
                    if(!Mathf.within(es.x, es.y, a.x, a.y, step)) continue;
                    a.fin = Math.min(a.fin + Mathf.dst(a.x, a.y, es.x, es.y) / a.len, 1f);
                    a.fade = es;
                    a.trail = tr;
                    fades.put(tr, a);
                    return;
                }
            });
        }
        gone.clear();

        if(fades.size == 0) return;
        for(ObjectMap.Entry<Trail, Arc> e : fades.entries()){
            Arc a = e.value;
            EffectState es = a.fade;
            if(es == null || !es.isAdded() || es.effect != Fx.trailFade || es.data != e.key || e.key.size() == 0){
                gone.add(a);
                continue;
            }
            ribbon(e.key, es.x, es.y, a);
        }
        for(int i = 0; i < gone.size; i++) fades.remove(gone.items[i].trail);
        gone.clear();
    }

    /** Высота дуги в доле пути fin (0..1). */
    static float height(Bullet b, float fin){
        return top(b.lifetime * b.vel.len()) * 4f * fin * (1f - fin);
    }

    /** Вершина дуги для пути длиной dist. */
    static float top(float dist){
        return Mathf.clamp(dist * 0.16f, 4f, maxH);
    }

    /** Точки ленты (x, y, ширина подряд): поле protected — берём рефлексией один раз. */
    static FloatSeq points(Trail tr) throws Exception{
        if(pointsField == null){
            pointsField = Trail.class.getDeclaredField("points");
            pointsField.setAccessible(true);
        }
        return (FloatSeq)pointsField.get(tr);
    }

    /**
     * Отражение ленты: каждая точка — ниже на сдвиг + высоту, на которой снаряд в ней был (по расстоянию до головы
     * (hx, hy) вдоль пути: fin точки = fin головы − пройденное/длина пути). Геометрия — как Trail.draw: ширина растёт
     * от хвоста к голове. Общее отражение ленты гасим маской «неба» вдоль неё.
     */
    static void ribbon(Trail tr, float hx, float hy, Arc a) throws Exception{
        FloatSeq seq = points(tr);
        int n = seq.size / 3;
        if(n < 2) return;
        if(pts.length < n * 3) pts = new float[n * 3 + 48];
        float[] it = seq.items;
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
        for(int i = 0; i < n; i++){
            float x = it[i * 3], y = it[i * 3 + 1], w = it[i * 3 + 2];
            float f = Mathf.clamp(a.fin - Mathf.dst(x, y, hx, hy) / a.len);
            float h = a.top * 4f * f * (1f - f);
            float ry = y - Reflections.shift - h * drop;
            pts[i * 3] = x;
            pts[i * 3 + 1] = ry;
            pts[i * 3 + 2] = w;
            //через точку — маски перекрываются (шаг ленты = скорость снаряда, 2–6 единиц)
            if((i & 1) == 0 || i == n - 1) Reflections.noReflect(x, y, a.width * Math.max(w, 0.3f) + 4f, Mathf.clamp(h / 8f));
            x0 = Math.min(x0, x);
            x1 = Math.max(x1, x);
            y0 = Math.min(y0, ry);
            y1 = Math.max(y1, ry);
        }
        float pad = a.width + 2f;
        if(!Reflections.liquidIn(x0 - pad, y0 - pad, x1 + pad, y1 + pad)) return;

        float hf = Mathf.clamp(a.fin), hh = a.top * 4f * hf * (1f - hf);
        float lastX = hx, lastY = hy - Reflections.shift - hh * drop, lastW = tr.width();
        float size = a.width / n, prev = 0f;
        for(int i = 0; i < n; i++){
            int o = i * 3;
            float px1 = pts[o], py1 = pts[o + 1], w1 = pts[o + 2];
            float px2, py2, w2;
            if(i < n - 1){
                px2 = pts[o + 3];
                py2 = pts[o + 4];
                w2 = pts[o + 5];
            }else{
                px2 = lastX;
                py2 = lastY;
                w2 = lastW;
            }
            float z2 = -Angles.angleRad(px1, py1, px2, py2);
            float z1 = i == 0 ? z2 : prev;
            prev = z2;
            if(w1 <= 0.001f || w2 <= 0.001f) continue;
            float cx = Mathf.sin(z1) * i * size * w1, cy = Mathf.cos(z1) * i * size * w1;
            float nx = Mathf.sin(z2) * (i + 1) * size * w2, ny = Mathf.cos(z2) * (i + 1) * size * w2;
            Reflections.mirrorQuad(px1 - cx, py1 - cy, px1 + cx, py1 + cy, px2 + nx, py2 + ny, px2 - nx, py2 - ny,
                a.color, 0.35f);
        }
    }

    /** Отражения кружков следа: все эффекты кадра, высота каждого запоминается при первой встрече. */
    static void dotTrails(){
        dotsNext.clear();
        Groups.draw.each(eachDot);
        IntFloatMap m = dots;
        dots = dotsNext;
        dotsNext = m;
    }

    static void dot(Drawc d){
        if(!(d instanceof EffectState es) || es.effect == null || es.lifetime <= 0f) return;
        float h = dots.get(es.id, -1f);
        if(h < 0f){
            h = born(es);
            if(h < 0f) return;
        }
        dotsNext.put(es.id, h);
        //у самой земли общее отражение честное
        if(h < 0.5f) return;

        float fout = Mathf.clamp(1f - es.time / es.lifetime), y = es.y - Reflections.shift - h * drop;
        float sky = Mathf.clamp(h / 8f);
        if(es.effect == Fx.artilleryTrailSmoke){
            //клубы разлетаются на 24 единицы
            float r = 6f + 12f * (1f - fout);
            Reflections.noReflect(es.x, es.y, 30f, sky);
            Reflections.mirror(Puffs.soft(), es.x, y, r * 2f, r * 2f, 0f, tmp.set(es.color).a(0.45f * fout).toFloatBits());
            return;
        }
        //ванильный кружок: радиус = rotation·fout; у чужих эффектов rotation может быть углом — берём небольшой
        float r = es.effect == Fx.artilleryTrail || es.effect == Fx.incendTrail ? es.rotation * fout : 2.5f * fout;
        if(r < 0.3f) return;
        Reflections.noReflect(es.x, es.y, r * 2.5f + 5f, sky);
        if(circle == null || !circle.found()) circle = Core.atlas.find("circle");
        Reflections.mirror(circle, es.x, y, r * 2.6f, r * 2.6f, 0f, tmp.set(es.color).a(0.95f).toFloatBits());
        Reflections.mirrorLight(es.x, y, r * 2.4f, 0.45f * fout);
    }

    /** Высота дуги для только что появившегося эффекта: -1 — не чей-то след, 0 — след, но чей, не нашли. */
    static float born(EffectState es){
        float best = Float.MAX_VALUE, h = -1f;
        for(int pass = 0; pass < 2; pass++){
            FloatSeq at = pass == 0 ? emit : emitPrev;
            Seq<Effect> fx = pass == 0 ? emitFx : emitFxPrev;
            for(int i = 0; i < fx.size; i++){
                if(!makes(fx.items[i], es.effect)) continue;
                if(h < 0f) h = 0f;
                int o = i * 4;
                float step = at.items[o + 3], d2 = Mathf.dst2(es.x, es.y, at.items[o], at.items[o + 1]);
                if(d2 <= step * step && d2 < best){
                    best = d2;
                    h = at.items[o + 2];
                }
            }
        }
        return h;
    }

    static boolean makes(Effect trail, Effect e){
        if(trail == e) return true;
        if(trail instanceof MultiEffect m){
            for(Effect part : m.effects){
                if(part == e) return true;
            }
        }
        return false;
    }

    static void bullet(Bullet b){
        if(!(b.type instanceof ArtilleryBulletType t) || b.lifetime <= 0f) return;
        float h = height(b, Mathf.clamp(b.time / b.lifetime));
        float size = Math.max(t.width, t.height);

        //общее отражение снаряда — только у самой земли (вылет из ствола, падение)
        Reflections.noReflect(b.x, b.y, size * 0.8f + 4f, Mathf.clamp(h / 8f));

        float rx = b.x, ry = b.y - Reflections.shift - h * drop;
        float shrink = t.shrinkInterp.apply(b.fout());
        float hh = t.height * ((1f - t.shrinkY) + t.shrinkY * shrink);
        float ww = t.width * ((1f - t.shrinkX) + t.shrinkX * shrink);
        float rot = b.rotation() - 90f + (t.spin != 0 ? Mathf.randomSeed(b.id, 360f) + b.time * t.spin : 0f) + t.rotationOffset;
        TextureRegion back = t.backRegion, front = t.frontRegion;
        if(back != null && back.found()) Reflections.mirror(back, rx, ry, ww, hh, rot, t.backColor.toFloatBits());
        if(front != null && front.found()) Reflections.mirror(front, rx, ry, ww, hh, rot, t.frontColor.toFloatBits());
        Reflections.mirrorLight(rx, ry, size * 0.9f + 3f, 0.45f);

        if(t.trailLength > 0 && b.trail != null && b.trail.size() > 1 && !trailBroken){
            float len = b.lifetime * b.vel.len();
            if(len > 1f){
                Arc a = live.get(b.id);
                //пули из пула: тот же id мог достаться новой пуле — старая тогда пропала, у новой своя лента
                if(a != null && a.trail != b.trail){
                    live.remove(b.id);
                    gone.add(a);
                    a = null;
                }
                if(a == null){
                    a = new Arc();
                    a.id = b.id;
                    live.put(b.id, a);
                }
                a.frame = frame;
                a.x = b.x;
                a.y = b.y;
                a.fin = Mathf.clamp(b.time / b.lifetime);
                a.len = len;
                a.lifetime = b.lifetime;
                a.top = top(len);
                a.width = t.trailWidth;
                a.color = t.trailColor.toFloatBits();
                a.trail = b.trail;
                a.fade = null;
                try{
                    ribbon(b.trail, b.x, b.y, a);
                }catch(Throwable e){
                    Log.err("[VFX+] lob trail reflections failed, disabled for this session", e);
                    trailBroken = true;
                }
            }
        }

        //кружки следа ваниль оставляет в точке снаряда — запоминаем, где он и на какой высоте (см. dot)
        if(t.trailEffect != null && t.trailEffect != Fx.none){
            emit.add(b.x, b.y, h, b.vel.len() * Math.max(Time.delta, 1f) * 2f + 3f);
            emitFx.add(t.trailEffect);
        }
    }
}
