package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.IntMap;
import arc.struct.IntSeq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Groups;
import mindustry.gen.Tankc;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;
import mindustry.world.Tile;
import mindustry.world.blocks.environment.Floor;

/**
 * Следы гусениц всем танкам (всё, у чего в UnitType есть treadRects: танки Эрекира и модовые).
 *
 * Положение каждой гусеницы считается ровно по формуле ванильной drawTank (центр прямоугольника treadRects[i],
 * зеркально по бортам, повёрнутый вместе с корпусом) — поэтому след ложится под настоящую гусеницу и у модовых
 * танков. Пока танк едет, за каждой гусеницей через равные шаги (два грунтозацепа) остаётся отпечаток:
 * лента шириной с гусеницу, повёрнутая по направлению хода этой самой гусеницы, поэтому при развороте на месте
 * следы получаются дугами, а при повороте — расходятся веером. Рисунок протектора (поперечные перемычки, канавка по центру)
 * запекается один раз в текстуру; цвет — тёмный оттенок среднего цвета пола под гусеницей, густота — от вида пола:
 * на песке/снегу/земле глубокий след, на камне слабее, на металле еле заметный; на воде, под постройками и в тумане
 * войны следов нет. Следы медленно бледнеют и стираются.
 *
 * Хранение — кольцо плоских массивов (без объектов на отпечаток): старые вытесняются новыми.
 */
final class Treads{
    /** Предел отпечатков на карте. Кольцо: при переполнении перезаписываются самые старые. */
    static final int cap = 5000;
    /** Длина одного отпечатка (мировые единицы) = два грунтозацепа по 4. Текстура — ровно на эту длину. */
    static final float STEP = 8f;
    /** Ниже блоков и пыли от гусениц (ванильный treadEffect рисуется на Layer.debris), над полом и подпалинами. */
    static final float zTread = Layer.scorch + 4f;

    static final float[] px = new float[cap], py = new float[cap], prot = new float[cap], pw = new float[cap], pborn = new float[cap];
    static final float[] pr = new float[cap], pg = new float[cap], pb = new float[cap], pa = new float[cap];
    static int head, filled;
    /** Время мира в тиках, идёт только вне паузы (как у остальных модулей). */
    static float now;
    static float dt;
    static int sweep;

    static final Rect view = new Rect();
    static final Color tmp = new Color();
    static TextureRegion region;

    /** Состояние гусениц одного танка: где был последний отпечаток каждой гусеницы. */
    static final class Trk{
        float[] lx, ly;
        boolean fresh = true;
        float seen;

        Trk(int n){
            lx = new float[n];
            ly = new float[n];
        }
    }

    static final IntMap<Trk> tracks = new IntMap<>();
    static final IntSeq dead = new IntSeq();
    static final Cons<Unit> eachUnit = Treads::unit;

    private Treads(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] treads", t);
                clear();
            }
        });
    }

    static void clear(){
        head = filled = 0;
        for(int i = 0; i < cap; i++) pa[i] = 0f;
        tracks.clear();
    }

    /**
     * Рисунок протектора 32×32: ось Y — вдоль гусеницы, 16 пикселей на грунтозацеп (в текстуре их два).
     * Перемычка по центру периода, зазоры на стыке периодов — и стыки соседних отпечатков получаются без шва.
     * Канавка по центру (направляющие гребни) и мягкие края; альфа — глубина, цвет белый (красится при рисовании).
     */
    static TextureRegion region(){
        if(region == null){
            int n = 32;
            Pixmap pix = new Pixmap(n, n);
            for(int y = 0; y < n; y++){
                float v = (y % 16) + 0.5f;
                float barD = Math.abs(v - 8f);
                //перемычка с мягкими краями; между ними — сплошная неглубокая колея
                float bar = Mathf.clamp((5.6f - barD) / 2.6f);
                bar = bar * bar * (3f - 2f * bar);
                for(int x = 0; x < n; x++){
                    float u = Math.abs(x + 0.5f - n / 2f) / (n / 2f);
                    //края: плавное затухание на последних ~12% ширины
                    float edge = Mathf.clamp((1f - u) / 0.14f);
                    edge = edge * edge * (3f - 2f * edge);
                    //канавка по центру: гребни-направляющие не продавливают грунт
                    float groove = 1f - 0.55f * Mathf.clamp((0.2f - u) / 0.1f);
                    float depth = 0.3f + 0.7f * bar * groove;
                    //мелкая неровность грунта, чтобы отпечаток не выглядел штампом
                    float h = (x * 73856093 ^ y * 19349663) & 0xff;
                    float grit = 0.84f + 0.16f * (h / 255f);
                    float a = Mathf.clamp(depth * edge * grit);
                    pix.set(x, y, Color.rgba8888(1f, 1f, 1f, a));
                }
            }
            Texture tex = new Texture(pix, true);
            tex.setFilter(Texture.TextureFilter.mipMapLinearLinear, Texture.TextureFilter.linear);
            pix.dispose();
            region = new TextureRegion(tex);
        }
        return region;
    }

    // ---------- источник: танки в кадре ----------

    static void unit(Unit u){
        if(u.dead || !(u instanceof Tankc)) return;
        UnitType type = u.type;
        if(type == null) return;
        Rect[] rects = type.treadRects;
        if(rects == null || rects.length == 0 || !type.treadRegion.found()) return;
        //танк на платформе/в полёте (модовые, перевозимые) оставлять следов не может
        if(u.isFlying() || u.elevation > 0.3f) return;
        if(u.inFogTo(Vars.player.team())) return;

        int n = rects.length * 2;
        Trk t = tracks.get(u.id);
        if(t == null || t.lx.length != n){
            t = new Trk(n);
            tracks.put(u.id, t);
        }
        float gap = now - t.seen;
        t.seen = now;
        //давно не попадал в кадр/в туман — след не тянем через всю карту
        boolean restart = t.fresh || gap > 20f;
        t.fresh = false;

        float rot = u.rotation - 90f;
        float cos = Mathf.cosDeg(rot), sin = Mathf.sinDeg(rot);
        for(int r = 0; r < rects.length; r++){
            Rect rc = rects[r];
            float w = rc.width / 4f;
            float yo = -(rc.y + rc.height / 2f);
            for(int s = 0; s < 2; s++){
                int k = r * 2 + s;
                float xo = -(rc.x + rc.width / 2f) * (s == 0 ? -1 : 1);
                //та же формула, что в UnitType.drawTank: смещение в пикселях спрайта, поворот по корпусу, /4 в мир
                float tx = u.x + (xo * cos - yo * sin) / 4f, ty = u.y + (xo * sin + yo * cos) / 4f;
                float dx = tx - t.lx[k], dy = ty - t.ly[k];
                float d = Mathf.len(dx, dy);
                if(restart || d > 48f){
                    t.lx[k] = tx;
                    t.ly[k] = ty;
                    continue;
                }
                int guard = 0;
                while(d >= STEP && guard++ < 5){
                    float ux = dx / d, uy = dy / d;
                    stamp(t.lx[k] + ux * STEP * 0.5f, t.ly[k] + uy * STEP * 0.5f, Mathf.angle(ux, uy), w);
                    t.lx[k] += ux * STEP;
                    t.ly[k] += uy * STEP;
                    dx = tx - t.lx[k];
                    dy = ty - t.ly[k];
                    d = Mathf.len(dx, dy);
                }
            }
        }
    }

    /** Один отпечаток: центр, направление хода (градусы), ширина гусеницы. Оттенок и густота — от пола под ним. */
    static void stamp(float x, float y, float ang, float w){
        Tile tile = Vars.world.tileWorld(x, y);
        if(tile == null || tile.build != null) return;
        Floor f = tile.floor();
        if(f == null || f.isLiquid) return;

        float depth;
        switch(Puffs.floorKind(f)){
            case Puffs.FL_DUSTY -> depth = 0.55f;
            case Puffs.FL_METAL -> depth = 0.2f;
            default -> depth = 0.36f;
        }
        Puffs.floorColor(f, tmp);

        int i = head;
        head = (head + 1) % cap;
        if(filled < cap) filled++;
        px[i] = x;
        py[i] = y;
        prot[i] = ang - 90f;
        pw[i] = w;
        pborn[i] = now;
        //тёмный оттенок цвета пола: на светлом (снег, песок) заметнее всего, на тёмном — мягко
        pr[i] = tmp.r * 0.5f;
        pg[i] = tmp.g * 0.5f;
        pb[i] = tmp.b * 0.5f;
        pa[i] = depth;
    }

    // ---------- отрисовка ----------

    static void draw(){
        float amount = Puffs.amount(FxSettings.treads);
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        now += dt;
        if(Vars.state.isMenu()) return;
        Core.camera.bounds(view);

        if(amount > 0f && dt > 0f){
            view.grow(64f);
            Groups.unit.intersect(view.x, view.y, view.width, view.height, eachUnit);
            //раз в ~5 секунд забываем танки, которых давно не видели (погибли, ушли в туман/из кадра)
            if(++sweep >= 300){
                sweep = 0;
                dead.clear();
                for(IntMap.Entry<Trk> e : tracks){
                    if(now - e.value.seen > 600f) dead.add(e.key);
                }
                for(int i = 0; i < dead.size; i++) tracks.remove(dead.get(i));
            }
            Core.camera.bounds(view);
        }
        if(filled <= 0 || amount <= 0f || !FxSettings.on()) return;

        //густоту и срок жизни ведёт ползунок: 100% — 25 секунд, больше — дольше и темнее
        float life = 1500f * Mathf.clamp(amount, 0.4f, 2f);
        float gain = Mathf.clamp(amount, 0f, 1.3f);
        float z = Draw.z();
        TextureRegion reg = region();
        view.grow(16f);
        Draw.z(zTread);
        for(int i = 0; i < filled; i++){
            float a = pa[i];
            if(a <= 0f) continue;
            float f = (now - pborn[i]) / life;
            if(f >= 1f){
                pa[i] = 0f;
                continue;
            }
            if(!view.contains(px[i], py[i])) continue;
            //первые две трети — как есть, потом плавно стирается
            float fade = 1f - Mathf.clamp((f - 0.6f) / 0.4f);
            Draw.color(pr[i], pg[i], pb[i], a * gain * fade * fade);
            Draw.rect(reg, px[i], py[i], pw[i], STEP * 1.04f, prot[i]);
        }
        Draw.reset();
        Draw.z(z);
    }
}
