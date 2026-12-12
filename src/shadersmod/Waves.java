package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.IntFloatMap;
import arc.util.Log;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.entities.bullet.ArtilleryBulletType;
import mindustry.entities.bullet.BombBulletType;
import mindustry.entities.bullet.BulletType;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.environment.Floor;

/**
 * Волны на воде (0.6.0, отзыв: «волны от кораблей, от шагов наземных юнитов по воде, от снарядов, которые попадают
 * в воду; у стреляющих навесом — ровные волны, у остальных — в сторону выстрела»).
 *
 * Волна — расходящееся кольцо (или дуга) на поверхности: светлый гребень цветом воды, перед ним тёмная ложбина,
 * всё прозрачное по краям. Рисуется над полом и отражениями (пол + 0.7), под всем остальным; ночью её, как и пол,
 * прячет темнота. Кусок кольца, попавший на сушу, постройку или стену, не рисуется — волна «разбивается о берег».
 *
 * Откуда берутся:
 *  - корабли (UnitType.naval): каждые полкорпуса пройденного пути — две дуги от носа назад-в-стороны (клин за кормой
 *    складывается сам, как у настоящего судна), плюс бурун за кормой;
 *  - шаги наземных юнитов по воде: обёртка над Floor.walkEffect жидких полов (ванильная рябь остаётся) — кольцо
 *    размером с юнита; у кораблей движок тоже зовёт этот эффект — их пропускаем, у них свой след;
 *  - снаряды: обёртка над hitEffect/despawnEffect каждого типа пули (ванильный эффект остаётся). Срабатывает, только
 *    если точка — открытая вода (не постройка, не юнит: попадание в цель волн не даёт). Навесные (ArtilleryBulletType,
 *    бомбы) — 2–3 ровных кольца одно за другим, прямой огонь — дуги вперёд по ходу снаряда и маленькое кольцо.
 *    Размер — от урона и радиуса взрыва.
 *
 * Обёртки ведут себя как исходный эффект (зовут его create), поэтому с выключенной настройкой — чистая ваниль.
 * Хранилище — кольцевой буфер на {@link #cap} волн без аллокаций; при переполнении затирается самая старая.
 */
final class Waves{
    static final int cap = 900;
    static final float zWaves = Layer.floor + 0.7f;

    //кольцевой буфер (SoA): центр, направление и раствор дуги (360 = кольцо), радиусы, время (отрицательное = задержка),
    //жизнь, толщина гребня, прозрачность, цвет воды, «вся волна на воде» (тогда куски не проверяем)
    static final float[] wx = new float[cap], wy = new float[cap], wrot = new float[cap], wspread = new float[cap],
        wr0 = new float[cap], wr1 = new float[cap], wt = new float[cap], wlife = new float[cap], ww = new float[cap],
        wa = new float[cap], wcr = new float[cap], wcg = new float[cap], wcb = new float[cap];
    static final boolean[] wwet = new boolean[cap], live = new boolean[cap];
    static int head, alive;

    static final IntFloatMap shipDist = new IntFloatMap();
    static final Rect view = new Rect();
    static final Color water = new Color();
    static float amount, dt;
    static long cleanAt;
    static boolean broken;

    //последнее «попадание» — hit и despawn одной пули бьют в одну точку в одном кадре
    static long lastFrame = -1;
    static float lastX, lastY;

    private Waves(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, () -> {
            if(broken) return;
            try{
                draw();
            }catch(Throwable t){
                Log.err("[VFX+] waves failed, disabled for this session", t);
                broken = true;
                Draw.reset();
            }
        });
        Log.info("[VFX+] waves on @ floors, @ bullet types", wrapFloors(), wrapBullets());
    }

    static void clear(){
        java.util.Arrays.fill(live, false);
        alive = 0;
        head = 0;
        shipDist.clear();
    }

    static float amount(){
        return broken ? 0f : Puffs.amount(FxSettings.waves);
    }

    // ---------- обёртки эффектов ----------

    /** Шаг по жидкому полу: ванильная рябь + наша волна. */
    static final class Walk extends Effect{
        final Effect original;

        Walk(Effect original){
            super(original.lifetime, e -> {});
            this.original = original;
            clip = original.clip;
            layer = original.layer;
        }

        @Override
        public void create(float x, float y, float rotation, Color color, Object data){
            original.create(x, y, rotation, color, data);
            try{
                step(x, y, rotation, color);
            }catch(Throwable t){
                Log.err("[VFX+] waves (step) failed, disabled", t);
                broken = true;
            }
        }
    }

    /** Попадание/исчезновение пули: ванильный эффект + волны, если это открытая вода. */
    static final class Hit extends Effect{
        final Effect original;
        final BulletType type;

        Hit(Effect original, BulletType type){
            super(original.lifetime, e -> {});
            this.original = original;
            this.type = type;
            clip = original.clip;
            layer = original.layer;
        }

        @Override
        public void create(float x, float y, float rotation, Color color, Object data){
            original.create(x, y, rotation, color, data);
            try{
                splash(type, x, y, rotation);
            }catch(Throwable t){
                Log.err("[VFX+] waves (bullet) failed, disabled", t);
                broken = true;
            }
        }
    }

    static int wrapFloors(){
        int n = 0;
        for(Block b : Vars.content.blocks()){
            if(!(b instanceof Floor f) || !f.isLiquid || f.walkEffect == null || f.walkEffect == Fx.none || f.walkEffect instanceof Walk) continue;
            f.walkEffect = new Walk(f.walkEffect);
            n++;
        }
        return n;
    }

    static int wrapBullets(){
        int n = 0;
        for(BulletType t : Vars.content.bullets()){
            //лазеры, лучи, огнемёты на месте (speed 0) бьют эффектом вдоль луча каждый кадр — им волн не надо
            if(t == null || t.speed < 0.1f) continue;
            if(t.hitEffect != null && !(t.hitEffect instanceof Hit)) t.hitEffect = new Hit(t.hitEffect, t);
            if(t.despawnEffect != null && !(t.despawnEffect instanceof Hit)) t.despawnEffect = new Hit(t.despawnEffect, t);
            n++;
        }
        return n;
    }

    // ---------- источники ----------

    /** Открытая вода в точке: жидкий пол, без постройки и стены. */
    static Tile openWater(float x, float y){
        Tile t = Vars.world.tileWorld(x, y);
        if(t == null || !t.floor().isLiquid || t.build != null || t.solid()) return null;
        return t;
    }

    static float hitX, hitY, hitPad;
    static boolean hitFound, hitNavalOnly;
    static final Cons<Unit> unitAt = u -> {
        if(hitFound || u.dead) return;
        if(hitNavalOnly && !u.type.naval) return;
        float r = u.hitSize / 2f + hitPad;
        if(Mathf.within(u.x, u.y, hitX, hitY, r)) hitFound = true;
    };

    static boolean unitAt(float x, float y, float pad, boolean navalOnly){
        hitX = x;
        hitY = y;
        hitPad = pad;
        hitFound = false;
        hitNavalOnly = navalOnly;
        Groups.unit.intersect(x - 40f, y - 40f, 80f, 80f, unitAt);
        return hitFound;
    }

    static void step(float x, float y, float scale, Color color){
        float m = amount();
        if(m <= 0f || Vars.headless) return;
        if(!Mathf.chance(Math.min(m, 1f))) return;
        if(openWater(x, y) == null) return;
        //корабль: движок зовёт рябь шагов и у него — у кораблей свой след
        if(unitAt(x, y, 1f, true)) return;
        scale = Mathf.clamp(scale, 0.4f, 4f);
        water.set(color == null ? Color.white : color);
        float r1 = 8f + scale * 9f;
        spawn(x, y, 0f, 360f, 1f + scale, r1, 0f, 48f + scale * 12f, 1.1f + scale * 0.45f, 0.85f, water);
        if(m > 1f && Mathf.chance(m - 1f)){
            spawn(x, y, 0f, 360f, 0.5f, r1 * 0.65f, 8f, 40f + scale * 10f, 0.9f + scale * 0.3f, 0.6f, water);
        }
    }

    static void splash(BulletType type, float x, float y, float rot){
        float m = amount();
        if(m <= 0f || Vars.headless) return;
        long f = Core.graphics.getFrameId();
        if(f == lastFrame && Mathf.within(x, y, lastX, lastY, 6f)) return;
        boolean lob = type instanceof ArtilleryBulletType || type instanceof BombBulletType;
        //зенитные (бьют только по воздуху) рвутся в небе — до воды не долетают
        if(!lob && !type.collidesGround) return;
        Tile t = openWater(x, y);
        if(t == null) return;
        //попал в юнита (стоящего в воде или летящего над ней) — это не вода
        if(unitAt(x, y, type.hitSize / 2f + 2f, false)) return;
        lastFrame = f;
        lastX = x;
        lastY = y;

        float p = Math.max(type.damage + type.splashDamage * 0.6f, 1f);
        float sp = Mathf.sqrt(p);
        float r = Mathf.clamp(5f + sp * 2f, 7f, 56f);
        if(type.splashDamageRadius > 0f) r = Math.max(r, Math.min(type.splashDamageRadius * 1.1f, 72f));
        //мелочь (пули duo) при «мало» — не каждая
        if(m < 1f && r < 20f && !Mathf.chance(m)) return;
        float w = Mathf.clamp(1f + sp * 0.13f, 1f, 3.6f);
        float life = 40f + r * 1.1f;
        water.set(t.getFloorColor());

        if(lob){
            int n = 2 + (r > 28f ? 1 : 0) + (m > 1.2f ? 1 : 0);
            for(int i = 0; i < n; i++){
                spawn(x, y, 0f, 360f, 1.5f + i, r * (1f - 0.2f * i), i * 7f, life * (1f - 0.12f * i), w * (1f - 0.15f * i),
                    0.95f - 0.22f * i, water);
            }
        }else{
            //прямой огонь: удар по касательной гонит воду вперёд — дуги вытянуты по выстрелу
            //(у пуль duo r ~11 — дуга в полторы клетки терялась на ряби текстуры, поэтому не меньше 10 и ×1.6)
            float rd = Math.max(r, 10f);
            spawn(x, y, rot, 64f, 2f, rd * 1.6f, 0f, life * 1.15f, w * 1.1f, 1f, water);
            spawn(x, y, rot, 44f, 1.5f, rd * 1.1f, 6f, life, w * 0.9f, 0.75f, water);
            spawn(x, y, 0f, 360f, 1f, rd * 0.4f, 0f, life * 0.6f, w * 0.7f, 0.5f, water);
            if(m > 1.2f) spawn(x, y, rot, 30f, 1f, rd * 0.7f, 12f, life * 0.8f, w * 0.7f, 0.5f, water);
        }
    }

    static final Cons<Unit> ship = Waves::ship;

    static void ship(Unit u){
        if(u.dead || !u.type.naval) return;
        float speed = u.vel.len();
        if(speed < 0.08f) return;
        float hs = u.hitSize;
        float step = Math.max(5f, hs * 0.45f) / Math.max(amount, 0.2f);
        float d = shipDist.get(u.id, 0f) + speed * dt;
        if(d < step){
            shipDist.put(u.id, d);
            return;
        }
        shipDist.put(u.id, d % step);
        float rot = u.rotation;
        float bx = u.x + Mathf.cosDeg(rot) * hs * 0.42f, by = u.y + Mathf.sinDeg(rot) * hs * 0.42f;
        Tile t = openWater(bx, by);
        if(t == null) return;
        water.set(t.getFloorColor());
        //медленный корабль режет воду слабее, но не до невидимости (на 0.35 «усы» терялись на ряби текстуры)
        float k = Mathf.clamp(0.6f + speed * 0.45f, 0.6f, 1f);
        float r1 = hs * 0.85f + 12f + speed * 8f;
        float life = 60f + hs;
        float w = 1.3f + hs / 18f;
        //нос режет воду: две дуги назад-в-стороны (клин складывается из череды таких дуг)
        spawn(bx, by, rot + 122f, 56f, hs * 0.2f, r1, 0f, life, w, k, water);
        spawn(bx, by, rot - 122f, 56f, hs * 0.2f, r1, 0f, life, w, k, water);
        //бурун за кормой
        float sx = u.x - Mathf.cosDeg(rot) * hs * 0.45f, sy = u.y - Mathf.sinDeg(rot) * hs * 0.45f;
        if(openWater(sx, sy) != null){
            spawn(sx, sy, rot + 180f, 80f, hs * 0.12f, hs * 0.5f + 7f, 0f, life * 0.6f, w * 0.8f, 0.7f * k, water);
        }
    }

    // ---------- буфер и рисование ----------

    static void spawn(float x, float y, float rot, float spread, float r0, float r1, float delay, float life, float width,
                      float alpha, Color c){
        int i = head;
        head = (head + 1) % cap;
        if(!live[i]) alive++;
        live[i] = true;
        wx[i] = x;
        wy[i] = y;
        wrot[i] = rot;
        wspread[i] = spread;
        wr0[i] = r0;
        wr1[i] = r1;
        wt[i] = -delay;
        wlife[i] = Math.max(life, 10f);
        ww[i] = width;
        wa[i] = Mathf.clamp(alpha);
        wcr[i] = c.r;
        wcg[i] = c.g;
        wcb[i] = c.b;
        wwet[i] = allWet(x, y, r1 + width * 2f);
    }

    /** Весь квадрат вокруг волны — открытая вода: тогда куски кольца не проверяем. */
    static boolean allWet(float x, float y, float r){
        int x0 = (int)((x - r) / Vars.tilesize + 0.5f), x1 = (int)((x + r) / Vars.tilesize + 0.5f);
        int y0 = (int)((y - r) / Vars.tilesize + 0.5f), y1 = (int)((y + r) / Vars.tilesize + 0.5f);
        for(int ty = y0; ty <= y1; ty++){
            for(int tx = x0; tx <= x1; tx++){
                Tile t = Vars.world.tile(tx, ty);
                if(t == null || !t.floor().isLiquid || t.build != null || t.solid()) return false;
            }
        }
        return true;
    }

    static void draw(){
        amount = amount();
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        if(amount <= 0f){
            if(alive > 0) clear();
            return;
        }
        Core.camera.bounds(view);

        //корабли в кадре (и чуть за ним — их волны заходят в кадр)
        Groups.unit.intersect(view.x - 120f, view.y - 120f, view.width + 240f, view.height + 240f, ship);
        if(Time.millis() > cleanAt){
            //раз в 20 с забываем накопленный путь — у погибших кораблей он иначе копился бы вечно
            shipDist.clear();
            cleanAt = Time.millis() + 20000L;
        }

        if(alive == 0) return;
        Draw.z(zWaves);
        for(int i = 0; i < cap; i++){
            if(!live[i]) continue;
            wt[i] += dt;
            if(wt[i] >= wlife[i]){
                live[i] = false;
                alive--;
                continue;
            }
            if(wt[i] < 0f) continue;
            float reach = wr1[i] + ww[i] * 3f;
            if(wx[i] + reach < view.x || wx[i] - reach > view.x + view.width
                || wy[i] + reach < view.y || wy[i] - reach > view.y + view.height) continue;
            drawWave(i);
        }
        Draw.color();
    }

    static void drawWave(int i){
        float fin = wt[i] / wlife[i];
        //расходится всё медленнее, к концу гаснет; появляется не мгновенно
        float grow = 1f - (float)Math.pow(1f - fin, 1.7f);
        float r = Mathf.lerp(wr0[i], wr1[i], grow);
        float w = ww[i] * (1f + fin * 0.7f);
        //настройка в основном про количество; при «мало» волны ещё и бледнее
        float a = wa[i] * Mathf.clamp(wt[i] / 5f) * (float)Math.pow(1f - fin, 1.2f) * (amount < 1f ? 0.5f + 0.5f * amount : 1f);
        if(a < 0.01f || r < 0.5f) return;

        float cr = wcr[i], cg = wcg[i], cb = wcb[i];
        //гребень — вода, высветленная к белому; ложбина — та же вода темнее
        float crestR = Mathf.lerp(cr, 1f, 0.72f), crestG = Mathf.lerp(cg, 1f, 0.72f), crestB = Mathf.lerp(cb, 1f, 0.72f);
        float darkR = cr * 0.4f, darkG = cg * 0.45f, darkB = cb * 0.55f;

        float spread = wspread[i];
        boolean ring = spread >= 359f;
        float a0 = ring ? 0f : wrot[i] - spread / 2f;
        int n = Mathf.clamp((int)(spread * Mathf.degRad * r / 3.5f), 5, 72);
        float step = spread / n;
        //профиль поперёк: прозрачно → ложбина → гребень (чуть внутри r) → прозрачно снаружи
        float re0 = Math.max(r - w * 2.6f, 0f), re1 = Math.max(r - w * 1.2f, 0f), re2 = Math.max(r - w * 0.2f, 0f), re3 = r + w * 0.6f;
        boolean wet = wwet[i];
        float cx = wx[i], cy = wy[i];

        float pc = Mathf.cosDeg(a0), ps = Mathf.sinDeg(a0), pt = ring ? 1f : 0f;
        for(int k = 1; k <= n; k++){
            float ang = a0 + step * k;
            float c = Mathf.cosDeg(ang), s = Mathf.sinDeg(ang);
            //дуга сходит на нет к концам
            float t = ring ? 1f : Mathf.sin(Mathf.PI * k / n);
            float mid = ang - step / 2f;
            if(wet || openWater(cx + Mathf.cosDeg(mid) * r, cy + Mathf.sinDeg(mid) * r) != null){
                float aA = a * pt, aB = a * t;
                float d0 = Color.toFloatBits(darkR, darkG, darkB, 0f);
                float d1a = Color.toFloatBits(darkR, darkG, darkB, 0.5f * aA), d1b = Color.toFloatBits(darkR, darkG, darkB, 0.5f * aB);
                float c2a = Color.toFloatBits(crestR, crestG, crestB, 0.95f * aA), c2b = Color.toFloatBits(crestR, crestG, crestB, 0.95f * aB);
                float c3 = Color.toFloatBits(crestR, crestG, crestB, 0f);
                //ложбина: прозрачно → тёмное
                Fill.quad(cx + pc * re0, cy + ps * re0, d0, cx + c * re0, cy + s * re0, d0,
                    cx + c * re1, cy + s * re1, d1b, cx + pc * re1, cy + ps * re1, d1a);
                //склон: тёмное → гребень
                Fill.quad(cx + pc * re1, cy + ps * re1, d1a, cx + c * re1, cy + s * re1, d1b,
                    cx + c * re2, cy + s * re2, c2b, cx + pc * re2, cy + ps * re2, c2a);
                //гребень → прозрачно
                Fill.quad(cx + pc * re2, cy + ps * re2, c2a, cx + c * re2, cy + s * re2, c2b,
                    cx + c * re3, cy + s * re3, c3, cx + pc * re3, cy + ps * re3, c3);
            }
            pc = c;
            ps = s;
            pt = t;
        }
    }
}
