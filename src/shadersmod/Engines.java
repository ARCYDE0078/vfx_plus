package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.IntMap;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.graphics.Trail;
import mindustry.type.UnitType;
import mindustry.type.UnitType.UnitEngine;

/**
 * Светящиеся части летающих юнитов — двигатели:
 *  1) след каждого двигателя при движении (свой Trail на двигатель, цвет двигателя + белая сердцевина);
 *     рисуется внутри захвата свечения PostFx → светится и отражается в жидкостях;
 *  2) сами двигатели ванильно рисуются на слое юнита (115 / 90) — вне захвата свечения, поэтому не светились
 *     и не отражались. Их копию рисуем ТОЛЬКО в буфер свечения (PostFx.endEmissive → drawGlows), уже после того,
 *     как буфер положен в сцену: на картинке двигатель не задваивается, а bloom и отражение получает.
 *
 * Следы ведём только юнитам в кадре; юнит пропал (умер, улетел за экран) — след укорачивается и исчезает.
 * Юнитам с ванильным следом (trailLength > 0) свой не добавляем.
 */
final class Engines{
    static final int maxEngines = 8, maxTracks = 220;
    /** Слои следа: под юнитом. Обычная авиация — 115, «низколетящая» (poly, mega…) — 90: ниже захвата свечения
     *  не опустить, поэтому её след на нижней границе захвата — он начинается у сопла и уходит назад. */
    static final float zHigh = Layer.effect + 0.01f, zLow = PostFx.zEmBegin + 0.01f;

    static final IntMap<Track> tracks = new IntMap<>();
    static int frame;
    static float amount, dt;
    static final Rect view = new Rect();
    static final Color tmp = new Color();

    /** Двигатели кадра для прохода «только в свечение»: x, y, радиус, цвет; сердцевина x, y. */
    static float[] glow = new float[6 * 128];
    static int glowCount;

    static final class Track{
        final Trail[] trails = new Trail[maxEngines];
        int count, seen;
        float layer, width;
        final float[] widths = new float[maxEngines];
        final Color color = new Color();
        final Color inner = new Color();
        boolean ownTrail;
    }

    private Engines(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> tracks.clear());
        Events.on(ResetEvent.class, e -> tracks.clear());
        Events.run(Trigger.draw, Engines::draw);
    }

    static final Cons<Unit> visit = Engines::visit;

    static void visit(Unit u){
        if(u.dead) return;
        UnitType type = u.type;
        if(type == null || type.engines.size == 0 || type.naval) return;
        float scale = type.useEngineElevation ? u.elevation : 1f;
        if(scale <= 0.05f) return;
        if(u.inFogTo(Vars.player.team())) return;

        Color color = type.engineColor == null ? u.team.color : type.engineColor;
        float rot = u.rotation - 90f;
        int n = Math.min(type.engines.size, maxEngines);
        boolean ownTrail = type.trailLength <= 0;

        Track t = tracks.get(u.id);
        if(t == null && ownTrail && tracks.size < maxTracks){
            t = new Track();
            t.count = n;
            for(int i = 0; i < n; i++){
                UnitEngine e = type.engines.get(i);
                //длина следа в точках (≈ тиках): крупным соплам длиннее
                t.trails[i] = new Trail(Mathf.clamp(Math.round(6f + e.radius * 1.1f), 6, 14));
                t.widths[i] = e.radius;
            }
            tracks.put(u.id, t);
        }
        if(t != null){
            t.seen = frame;
            t.layer = type.lowAltitude ? zLow : zHigh;
            t.color.set(color);
            t.inner.set(type.engineColorInner);
        }

        for(int i = 0; i < n; i++){
            UnitEngine e = type.engines.get(i);
            Tmp.v1.set(e.x, e.y).rotate(rot);
            float ex = u.x + Tmp.v1.x, ey = u.y + Tmp.v1.y;
            //копия для свечения — БЕЗ ванильной пульсации радиуса (absin, период ~25 тиков): bloom раздувал её
            //в 2.5 раза (замер стенда: размах яркости у сопла eclipse 4.4 без мода → 11 с модом), и у крупной
            //авиации ореол «дёргался» (0.5.6). Радиус — средний за пульс: r·(1 + 1/8). Спрайт ваниль пульсирует сама
            float rad = e.radius * 1.125f * scale;

            if(t != null && dt > 0f && i < t.count) t.trails[i].update(ex, ey, scale);

            //копия сопла — для буфера свечения
            if(glowCount * 6 + 6 > glow.length){
                if(glow.length >= 6 * 1024) continue;
                float[] next = new float[glow.length * 2];
                System.arraycopy(glow, 0, next, 0, glow.length);
                glow = next;
            }
            int o = glowCount * 6;
            glow[o] = ex;
            glow[o + 1] = ey;
            glow[o + 2] = rad;
            glow[o + 3] = color.toFloatBits();
            glow[o + 4] = ex - Angles.trnsx(rot + e.rotation, rad / 4f);
            glow[o + 5] = ey - Angles.trnsy(rot + e.rotation, rad / 4f);
            glowCount++;
        }
    }

    static void draw(){
        glowCount = 0;
        amount = FxSettings.on() ? FxSettings.get(FxSettings.trails) / 100f : 0f;
        if(amount <= 0f || Vars.state.isMenu()){
            if(tracks.size > 0) tracks.clear();
            return;
        }
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        if(dt > 0f) frame++;

        Core.camera.bounds(view);
        Groups.unit.intersect(view.x - 60f, view.y - 60f, view.width + 120f, view.height + 120f, visit);

        if(tracks.size == 0) return;
        float z = Draw.z();
        float wScl = Mathf.clamp(amount, 0.2f, 2f);

        var it = tracks.values().iterator();
        while(it.hasNext()){
            Track t = it.next();
            boolean gone = t.seen != frame;
            int left = 0;
            for(int i = 0; i < t.count; i++){
                Trail tr = t.trails[i];
                //юнита нет в кадре — след догорает (в паузе замирает)
                if(gone && dt > 0f) tr.shorten();
                left += tr.size();
            }
            if(gone && left == 0){
                it.remove();
                continue;
            }

            Draw.z(t.layer);
            for(int i = 0; i < t.count; i++){
                Trail tr = t.trails[i];
                if(tr.size() < 2) continue;
                float w = t.widths[i] * wScl;
                //внешний слой — цвет двигателя, полупрозрачный; внутри — горячая светлая сердцевина
                tmp.set(t.color).a(0.45f);
                tr.draw(tmp, w);
                tmp.set(t.inner).a(0.5f);
                tr.draw(tmp, w * 0.4f);
            }
        }
        Draw.reset();
        Draw.z(z);
    }

    /** Копии сопел в буфер свечения (вызывает PostFx, буфер emissive уже привязан). */
    static void drawGlows(){
        for(int i = 0; i < glowCount; i++){
            int o = i * 6;
            Draw.color(glow[o + 3]);
            Fill.circle(glow[o], glow[o + 1], glow[o + 2]);
            Draw.color(Color.white);
            Fill.circle(glow[o + 4], glow[o + 5], glow[o + 2] / 2f);
        }
        Draw.reset();
    }
}
