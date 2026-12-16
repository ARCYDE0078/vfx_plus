package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.BlockDestroyEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;
import mindustry.type.unit.MissileUnitType;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.environment.Floor;

/**
 * Разрушение на куски: при гибели юнита/постройки его иконку (fullIcon) раскалываем на рваные обломки разного размера
 * и разбрасываем их как отдельные спрайты (Draw.vert с uv исходной иконки — кусок выглядит частью настоящего спрайта).
 *
 * Как колется (0.4.1, «чтобы было реалистичнее»; раньше — ровная сетка одинаковых четырёхугольников, «конфетти»):
 *  - последовательные прямые разломы: каждый раз ломаем самый крупный (по ВИДИМОЙ площади) кусок поперёк его длинной
 *    оси, изредка — вдоль (выходят длинные щепки). Куски угловатые, с острыми углами и разной площадью.
 *    (Пробовали диаграмму Вороного — куски выходили округлыми «камешками», у металла так не бывает.)
 *  - 1–2 «остова» у центра масс почти не ломаются — крупные куски корпуса, которые остаются на месте гибели;
 *  - видимость — по маскам иконок (IconMask): прозрачную часть иконки не ломаем и в массу не считаем;
 *  - края ломаные (середина длинной стороны чуть сдвинута поперёк), плюс горсть крошки-треугольников;
 *  - кусок рисуется веером от центра (до MAXV вершин), поворачивается вокруг центра ВИДИМОЙ части.
 *
 * Как выглядит:
 *  - тёмная обводка, сдвинутая вниз, — толщина листа брони; сам кусок темнее и грязнее (копоть подмесом);
 *  - цветные вставки юнита (cell) перекрашиваются в цвет команды погибшего (в иконке запечён цвет sharded);
 *  - жар: шкала остывания белый → жёлтый → оранжевый → тёмно-красный, края светятся ярче середины (веер с
 *    разной альфой в центре и на ободе), остывший кусок закопчён; крупные горячие обломки дымят.
 *
 * Физика по массе (площадь видимой части): тяжёлые летят ближе и ниже и почти не прыгают, остов остаётся на месте,
 * мелочь летит быстро и далеко, скачет и проскальзывает. При ударе о землю — пыль цвета пола и искры от горячих.
 * В полёте быстрые куски смазаны (задняя половина растянута против скорости, полупрозрачно).
 *
 * Ванильные эффекты (взрыв, обломки-декали, тряска) не трогаем — куски добавляются поверх.
 * Только косметика на клиенте: события гибели приходят и в сетевой игре (Units.unitDestroy / Tile.buildDestroyed).
 */
final class Shards{
    /** Кольцевой буфер: новый кусок затирает самый старый, поэтому при массовой гибели нагрузка не растёт. */
    static final int cap = 1600;
    static final Shard[] ring = new Shard[cap];
    static int head, alive;

    /** Вершин на ободе куска (+1 центр веера); у наложения цвета команды — до +4 от обрезки по рамке клетки. */
    static final int MAXV = 12, MAXV2 = MAXV + 4;
    static final int R = IconMask.R;

    static final float gravity = 0.11f;
    /** Слой летящего куска: выше построек и наземных юнитов, ниже авиации. */
    static final float zAir = Layer.flyingUnitLow - 0.5f;
    /** Слой лежащего куска: над декалями обломков (debris 20), под постройками (30). */
    static final float zGround = Layer.debris + 1f;
    /** Раскалённая копия летящего куска: внутри диапазона захвата свечения PostFx (bullet-0.03 … effect+0.03). */
    static final float zHeat = Layer.bullet + 0.5f;

    /** Цвет жара по умолчанию (им же пользуется Props для горячих ресурсов). */
    static final Color hot = new Color(1f, 0.45f, 0.12f, 1f);
    /** Обводка/торец куска — тёмный металл (ванильная обводка юнитов #565666, только темнее: это тень торца). */
    static final float olR = 0.17f, olG = 0.17f, olB = 0.21f;
    /** Копоть и грязь (подмес к телу куска). */
    static final float sootR = 0.13f, sootG = 0.115f, sootB = 0.1f;

    static final float[] verts = new float[24];
    static final float[] wx = new float[MAXV2 + 1], wy = new float[MAXV2 + 1];
    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color lightColor = new Color(), heatC = new Color(), tmpC = new Color();

    // ---------- рабочие буферы раскола ----------
    /** Куски в процессе разлома: выпуклые многоугольники (каждый разлом прямой — выпуклость сохраняется). */
    static final int MAXP = 72, PV = 32;
    static final float[][] plX = new float[MAXP][PV], plY = new float[MAXP][PV];
    static final int[] plN = new int[MAXP];
    /** Видимая площадь и её центр, есть ли в куске вставка цвета команды, «не ломается» (разлом не удался), остов (биты 1/2). */
    static final float[] plVis = new float[MAXP], plVx = new float[MAXP], plVy = new float[MAXP];
    static final boolean[] plCell = new boolean[MAXP], plDone = new boolean[MAXP];
    static final int[] plHull = new int[MAXP];
    /** Многоугольник при отсечении полуплоскостями (меняются местами после каждого отсечения). */
    static float[] ax = new float[96], ay = new float[96], bx = new float[96], by = new float[96];
    static final float[] jx = new float[MAXV], jy = new float[MAXV];
    /** Непрозрачные ячейки маски текущей иконки. */
    static final short[] opaque = new short[R * R];
    static int opaqueN;

    /** Контекст текущего раскола (чтобы не тащить два десятка параметров через все функции). */
    static TextureRegion cr, cellR;
    static byte[] cMask, cellMask;
    static Color cTeam;
    /** Без маски: юнит режется по вписанному эллипсу, постройка — по всему квадрату. */
    static boolean cEllipse;
    static float cw, ch, ccx, ccy, cCos, cSin, cRot, cSpeed, cBvx, cBvy, cZ0, cHeat0, cLife, cAvgArea, cMaxDist, cRb;
    /** Точки «остовов» (кусок, в котором точка лежит, ломается неохотно) и их число. */
    static float h1x, h1y, h2x, h2y;
    static int nBig;

    static final class Shard{
        boolean active, landed, sinking, big, crumb, cell;
        Texture tex, tex2;
        int k, k2;
        /** Вершины относительно центра видимой части (0 — центр веера, 1..k — обод), их uv в иконке
         *  и единичные векторы наружу (для обводки). */
        final float[] lx = new float[MAXV + 1], ly = new float[MAXV + 1], u = new float[MAXV + 1], v = new float[MAXV + 1],
            ex = new float[MAXV + 1], ey = new float[MAXV + 1];
        /** Наложение цвета команды: тот же кусок, обрезанный рамкой клетки (за рамкой uv клетки попали бы в соседей по атласу). */
        final float[] lx2 = new float[MAXV2 + 1], ly2 = new float[MAXV2 + 1], u2 = new float[MAXV2 + 1], v2 = new float[MAXV2 + 1];
        float x, y, z, vx, vy, vz, rot, vrot, drag;
        float life, lifetime, heat, heat0, heatDecay, shade, sink, wear;
        /** Относительный размер (√площади / средний кусок), «масса» для разлёта; размер в мире; радиус от центра. */
        float rel, massK, size, radius;
        /** Множитель цвета тела (обугленное, ледяное…), постоянный подмес (иней, сок), цвет жара, цвет команды. */
        float tr, tg, tb, mr, mg, mb, ma, hr, hg, hb, kr, kg, kb;
        /** Скольжение после падения: 1 = обычное трение, больше — дольше едет (лёд). */
        float slide;
    }

    /**
     * Как разлетаются куски: множители к обычному разлёту + цвета. Обычная гибель — STD;
     * особые смерти (по типу добившего снаряда) собирает DeathFx.
     */
    static final class Style{
        /** Число кусков (×), радиальная скорость (×), подброс (×), начальный жар (×), длительность жара (×). */
        float count = 1f, speed = 1f, lift = 1f, heat = 1f, heatLife = 1f, slide = 1f;
        /** Добавочная скорость вдоль выстрела (пробитие насквозь) и её направление. */
        float push, pushAngle;
        float tr = 1f, tg = 0.96f, tb = 0.92f;
        float mr, mg, mb, ma;
        float hr = 1f, hg = 0.45f, hb = 0.12f;

        Style reset(){
            count = speed = lift = heat = heatLife = slide = 1f;
            push = pushAngle = 0f;
            tr = 1f; tg = 0.96f; tb = 0.92f;
            mr = mg = mb = ma = 0f;
            hr = 1f; hg = 0.45f; hb = 0.12f;
            return this;
        }

        Style tint(float r, float g, float b){
            tr = r; tg = g; tb = b;
            return this;
        }

        Style mix(float r, float g, float b, float a){
            mr = r; mg = g; mb = b; ma = a;
            return this;
        }

        Style hot(float r, float g, float b){
            hr = r; hg = g; hb = b;
            return this;
        }
    }

    /** Обычная гибель (и все постройки). */
    static final Style std = new Style();
    static Style cur = std;
    /** Не null — shatter() складывает куски сюда (без физики и без кольца): так AssembleFx получает готовые детали юнита. */
    static arc.struct.Seq<Shard> capture;

    private Shards(){}

    static void init(){
        for(int i = 0; i < cap; i++) ring[i] = new Shard();
        //init зовётся из ClientLoadEvent: GL-контекст есть, мир ещё не рисуется — можно рисовать в свой буфер
        IconMask.build();

        //гибель юнитов ловит DeathFx: ему нужно дождаться, какой снаряд добил (событие о нём приходит ПОСЛЕ UnitDestroyEvent)
        Events.on(BlockDestroyEvent.class, e -> {
            try{
                onBlock(e.tile);
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] shards (block)", t);
            }
        });
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, Shards::draw);
    }

    static void clear(){
        for(Shard s : ring) s.active = false;
        alive = 0;
    }

    static float amount(){
        if(!FxSettings.on()) return 0f;
        return FxSettings.get(FxSettings.shards) / 100f;
    }

    /** Источник в кадре (с запасом на разлёт)? Вне экрана куски никто не увидит — не тратим на них кольцо. */
    static boolean visible(float x, float y, float margin){
        Core.camera.bounds(view);
        view.grow(margin * 2f);
        return view.contains(x, y);
    }

    /** Годится ли юнит для кусков (проверять, пока он ещё в мире: туман войны, кадр). */
    static boolean canShatter(Unit unit){
        if(amount() <= 0f || unit == null || Vars.state.isMenu()) return false;
        UnitType type = unit.type;
        //ракеты-юниты (quell, disrupt…) «умирают» при каждом попадании — сыпать на них куски незачем
        if(type == null || type instanceof MissileUnitType || !type.drawBody) return false;
        if(unit.inFogTo(Vars.player.team())) return false;
        if(!visible(unit.x, unit.y, 80f)) return false;
        TextureRegion r = type.fullIcon;
        return r != null && r.found();
    }

    /** Куски юнита по снимку его состояния на момент гибели (сам юнит к этому времени уже убран из мира). */
    static void onUnit(UnitType type, Team team, float x, float y, float rotation, float size, float z0, float vx, float vy, Style st){
        float a = amount();
        if(a <= 0f) return;
        TextureRegion r = type.fullIcon;
        cur = st;
        //прежняя сетка n×n → столько же кусков, но разного размера; плюс крошка
        float nf = (size / 4f + 1f) * Mathf.sqrt(a) * Mathf.sqrt(st.count);
        int pieces = Mathf.clamp(Math.round(nf * nf * 0.75f), 3, 64);
        int crumbs = Mathf.clamp(Math.round(pieces * 0.45f), 2, 22);
        float speed = (0.85f + size / 40f) * st.speed;
        TextureRegion cell = team == null ? null : IconMask.cells.get(type);
        shatter(r, IconMask.get(r), true, cell, cell == null ? null : IconMask.cellMasks.get(type), team == null ? null : team.color,
            x, y, rotation - 90f, pieces, crumbs, speed, vx, vy, z0, st.heat);
        cur = std;
    }

    static void onBlock(Tile tile){
        float a = amount();
        if(a <= 0f || tile == null || Vars.state.isMenu()) return;
        Building build = tile.build;
        if(build == null) return;
        if(build.inFogTo(Vars.player.team())) return;
        if(!visible(build.x, build.y, 80f)) return;

        Block block = build.block;
        //недостроенное здание рисуется как будущий блок — его и бьём
        if(build instanceof ConstructBuild cb && cb.current != null) block = cb.current;
        TextureRegion r = block.fullIcon;
        if(r == null || !r.found()) return;

        float nf = (block.size * 2 + 1) * Mathf.sqrt(a);
        int pieces = Mathf.clamp(Math.round(nf * nf * 0.75f), 3, 64);
        int crumbs = Mathf.clamp(Math.round(pieces * 0.4f), 2, 20);
        float speed = 0.7f + block.size * 0.22f;
        float rot = block.rotate ? build.rotdeg() : 0f;
        //постройки почти целиком непрозрачные квадраты — без маски, по всему квадрату
        shatter(r, null, false, null, null, null, build.x, build.y, rot, pieces, crumbs, speed, 0f, 0f, 2f, 0.9f);
    }

    /** Обугленный корпус посадочной капсулы: тёмные куски, недалеко и с долгим жаром. */
    static final Style charred = new Style().tint(0.3f, 0.27f, 0.25f).hot(1f, 0.38f, 0.08f);

    /** Сгоревшая капсула (Wrecks) разваливается; режем по эллипсу — пустые углы спрайта и так прозрачны. */
    static void onWreck(TextureRegion r, float x, float y, float rot){
        float a = amount();
        if(a <= 0f || r == null || !r.found()) return;
        charred.lift = 0.6f;
        charred.heatLife = 1.4f;
        cur = charred;
        int pieces = Mathf.clamp(Math.round(13f * a), 3, 40);
        shatter(r, null, true, null, null, null, x, y, rot, pieces, Mathf.clamp(pieces / 2, 2, 20), 0.6f, 0f, 0f, 3f, 0.75f);
        cur = std;
    }

    // ---------- раскол ----------

    /** Альфа маски в нормированных координатах иконки (0..1, y вверх). Без маски — эллипс (юниты) или весь квадрат. */
    static float alphaAt(byte[] m, boolean ellipse, float nx, float ny){
        if(m == null){
            if(!ellipse) return 1f;
            float ex = nx * 2f - 1f, ey = ny * 2f - 1f;
            return ex * ex + ey * ey <= 1.05f ? 1f : 0f;
        }
        int i = Mathf.clamp((int)(nx * R), 0, R - 1), j = Mathf.clamp((int)(ny * R), 0, R - 1);
        return (m[j * R + i] & 0xff) / 255f;
    }

    static void shatter(TextureRegion r, byte[] mask, boolean ellipse, TextureRegion cell, byte[] cMaskIn, Color team,
                        float cx, float cy, float rotDeg, int pieces, int crumbs, float speed, float bvx, float bvy, float z0, float heat0){
        float w = r.width * r.scl(), h = r.height * r.scl();
        if(w <= 0f || h <= 0f) return;
        float cellW = w / R, cellH = h / R;

        cr = r;
        cMask = mask;
        cEllipse = ellipse;

        //непрозрачные ячейки и их рамка
        opaqueN = 0;
        int i0 = R, i1 = -1, j0 = R, j1 = -1;
        float ox = 0f, oy = 0f;
        for(int j = 0; j < R; j++){
            for(int i = 0; i < R; i++){
                if(alphaAt(mask, ellipse, (i + 0.5f) / R, (j + 0.5f) / R) < 0.35f) continue;
                opaque[opaqueN++] = (short)(j * R + i);
                i0 = Math.min(i0, i); i1 = Math.max(i1, i);
                j0 = Math.min(j0, j); j1 = Math.max(j1, j);
                ox += (i + 0.5f) * cellW - w / 2f;
                oy += (j + 0.5f) * cellH - h / 2f;
            }
        }
        if(opaqueN == 0) return;
        ox /= opaqueN;
        oy /= opaqueN;
        float minX = Math.max(-w / 2f, (i0 - 0.5f) * cellW - w / 2f), maxX = Math.min(w / 2f, (i1 + 1.5f) * cellW - w / 2f);
        float minY = Math.max(-h / 2f, (j0 - 0.5f) * cellH - h / 2f), maxY = Math.min(h / 2f, (j1 + 1.5f) * cellH - h / 2f);
        float area = opaqueN * cellW * cellH;

        cellR = cell;
        cellMask = cMaskIn;
        cTeam = team;
        cw = w;
        ch = h;
        ccx = cx;
        ccy = cy;
        cRot = rotDeg;
        cCos = Mathf.cosDeg(rotDeg);
        cSin = Mathf.sinDeg(rotDeg);
        cSpeed = speed;
        cBvx = bvx;
        cBvy = bvy;
        cZ0 = z0;
        cHeat0 = heat0;
        cLife = FxSettings.get(FxSettings.shardLife) * 60f;
        cAvgArea = area / pieces;
        cMaxDist = Math.max(maxX - minX, maxY - minY) * 0.5f;
        cRb = Mathf.sqrt(area / (Mathf.pi * pieces));

        //остовы: первый — в центре масс, второй — рядом (по непрозрачному); куски с ними ломаются, только пока велики
        nBig = pieces < 6 ? 0 : pieces < 30 ? 1 : 2;
        h1x = ox;
        h1y = oy;
        if(nBig == 2){
            boolean found = false;
            for(int t = 0; t < 8 && !found; t++){
                float ang = rand.random(360f), d = Mathf.sqrt(area) * rand.random(0.22f, 0.34f);
                h2x = ox + Mathf.cosDeg(ang) * d;
                h2y = oy + Mathf.sinDeg(ang) * d;
                found = alphaAt(mask, ellipse, h2x / w + 0.5f, h2y / h + 0.5f) >= 0.35f;
            }
            if(!found) nBig = 1;
        }
        float lim1 = area * (nBig == 2 ? 0.13f : 0.2f), lim2 = area * 0.1f;

        //разломы: начинаем с рамки непрозрачной части, каждый раз ломаем самый крупный кусок
        ax[0] = minX; ay[0] = minY;
        ax[1] = maxX; ay[1] = minY;
        ax[2] = maxX; ay[2] = maxY;
        ax[3] = minX; ay[3] = maxY;
        store(0, 4);
        measure(0);
        int n = 1;
        float minVis = cellW * cellH * 0.5f;
        for(int guard = 0; n < pieces && n < MAXP && guard < pieces * 3; guard++){
            int best = -1;
            float bw = minVis;
            for(int i = 0; i < n; i++){
                if(plDone[i]) continue;
                float wt = plVis[i];
                if((plHull[i] & 1) != 0 && plVis[i] < lim1) wt *= 0.05f;
                if((plHull[i] & 2) != 0 && plVis[i] < lim2) wt *= 0.05f;
                if(wt > bw){
                    bw = wt;
                    best = i;
                }
            }
            if(best < 0) break;
            if(cut(best, n)) n++;
            else plDone[best] = true;
        }

        for(int i = 0; i < n; i++){
            if(plVis[i] > 0f) emit(i, (plHull[i] & 1) != 0 && nBig >= 1 && plVis[i] >= area * 0.06f
                || (plHull[i] & 2) != 0 && nBig >= 2 && plVis[i] >= area * 0.05f);
        }

        //крошка: мелкие рваные треугольники/четырёхугольники по непрозрачной части
        for(int c = 0; c < crumbs; c++){
            int cell0 = opaque[rand.random(opaqueN - 1)];
            float px = ((cell0 % R) + rand.random(1f)) * cellW - w / 2f;
            float py = ((cell0 / R) + rand.random(1f)) * cellH - h / 2f;
            float rc = Math.max(0.6f, cRb * 0.3f) * rand.random(0.6f, 1.1f);
            int vn = rand.chance(0.6f) ? 3 : 4;
            float a0 = rand.random(360f);
            for(int v = 0; v < vn; v++){
                float ang = a0 + 360f * v / vn + rand.range(60f / vn);
                float rr = rc * rand.random(0.6f, 1.2f);
                ax[v] = Mathf.clamp(px + Mathf.cosDeg(ang) * rr, -w / 2f, w / 2f);
                ay[v] = Mathf.clamp(py + Mathf.sinDeg(ang) * rr, -h / 2f, h / 2f);
            }
            crumb(vn);
        }
    }

    /** Кусок i → рабочий многоугольник ax/ay; возвращает число вершин. */
    static int load(int i){
        int m = plN[i];
        System.arraycopy(plX[i], 0, ax, 0, m);
        System.arraycopy(plY[i], 0, ay, 0, m);
        return m;
    }

    static void store(int i, int m){
        System.arraycopy(ax, 0, plX[i], 0, m);
        System.arraycopy(ay, 0, plY[i], 0, m);
        plN[i] = m;
    }

    /** Видимая площадь куска i (по маске), её центр, есть ли вставка цвета команды, в каком остове лежит. */
    static void measure(int i){
        int m = load(i);
        float pa = polyArea(m), gcx = polyCx, gcy = polyCy;
        float w = cw, h = ch, cellW = w / R, cellH = h / R;
        float minX = ax[0], maxX = ax[0], minY = ay[0], maxY = ay[0];
        for(int v = 1; v < m; v++){
            minX = Math.min(minX, ax[v]); maxX = Math.max(maxX, ax[v]);
            minY = Math.min(minY, ay[v]); maxY = Math.max(maxY, ay[v]);
        }
        int ci0 = Math.max(0, (int)((minX / w + 0.5f) * R)), ci1 = Math.min(R - 1, (int)((maxX / w + 0.5f) * R));
        int cj0 = Math.max(0, (int)((minY / h + 0.5f) * R)), cj1 = Math.min(R - 1, (int)((maxY / h + 0.5f) * R));
        float vis = 0f, vx = 0f, vy = 0f;
        boolean cellHit = false;
        for(int j = cj0; j <= cj1; j++){
            float y = (j + 0.5f) * cellH - h / 2f;
            for(int ii = ci0; ii <= ci1; ii++){
                float x = (ii + 0.5f) * cellW - w / 2f;
                if(!inside(m, x, y)) continue;
                float al = alphaAt(cMask, cEllipse, (ii + 0.5f) / R, (j + 0.5f) / R);
                if(al < 0.2f) continue;
                vis += al;
                vx += al * x;
                vy += al * y;
                if(cellMask != null && !cellHit && (cellMask[j * R + ii] & 0xff) > 25) cellHit = true;
            }
        }
        if(vis <= 0f){
            //кусок меньше ячейки маски: смотрим маску в его центре
            if(pa > 0f && alphaAt(cMask, cEllipse, gcx / w + 0.5f, gcy / h + 0.5f) >= 0.35f){
                plVis[i] = pa;
                plVx[i] = gcx;
                plVy[i] = gcy;
                cellHit = cellMask != null && alphaAt(cellMask, false, gcx / w + 0.5f, gcy / h + 0.5f) > 0.1f;
            }else{
                plVis[i] = 0f;
                plVx[i] = gcx;
                plVy[i] = gcy;
            }
        }else{
            plVis[i] = Math.min(pa, vis * cellW * cellH);
            plVx[i] = vx / vis;
            plVy[i] = vy / vis;
        }
        plCell[i] = cellHit;
        plDone[i] = false;
        int hull = 0;
        if(nBig >= 1 && inside(m, h1x, h1y)) hull |= 1;
        if(nBig >= 2 && inside(m, h2x, h2y)) hull |= 2;
        plHull[i] = hull;
    }

    /**
     * Разлом куска i прямой линией: половина остаётся в i, вторая уходит в j. Линия — через центр видимой части
     * со сдвигом, поперёк длинной оси (±40°); иногда вдоль оси — длинная щепка. false — не вышло за 4 попытки.
     */
    static boolean cut(int i, int j){
        int m = load(i);
        float cx = plVx[i], cy = plVy[i];
        //длинная ось: самая дальняя от центра вершина и самая дальняя от неё
        int a = 0;
        float best = -1f;
        for(int v = 0; v < m; v++){
            float d = Mathf.dst2(ax[v], ay[v], cx, cy);
            if(d > best){
                best = d;
                a = v;
            }
        }
        int b = a;
        best = -1f;
        for(int v = 0; v < m; v++){
            float d = Mathf.dst2(ax[v], ay[v], ax[a], ay[a]);
            if(d > best){
                best = d;
                b = v;
            }
        }
        float len = Mathf.sqrt(best);
        if(len < 0.05f) return false;
        float axis = Mathf.angle(ax[b] - ax[a], ay[b] - ay[a]);
        float minArea = Math.max(0.08f, cw * ch / (R * R) * 0.3f);

        for(int t = 0; t < 4; t++){
            boolean splinter = rand.chance(0.18f);
            //нормаль к линии разлома: вдоль оси → линия поперёк (делит длину); поперёк оси → щепка вдоль
            float ang = axis + (splinter ? 90f + rand.range(15f) : rand.range(40f));
            float nx = Mathf.cosDeg(ang), ny = Mathf.sinDeg(ang);
            float c = nx * cx + ny * cy + rand.range(splinter ? 0.12f : 0.22f) * len;

            int ma = clip(load(i), nx, ny, c);
            if(ma < 3 || ma > PV || polyArea(ma) < minArea) continue;
            store(j, ma);
            int mb = clip(load(i), -nx, -ny, -c);
            if(mb < 3 || mb > PV || polyArea(mb) < minArea) continue;
            store(i, mb);
            measure(i);
            measure(j);
            return true;
        }
        return false;
    }

    /** Отрезать от многоугольника (ax, ay; m вершин, против часовой) всё, где nx*x + ny*y > c. */
    static int clip(int m, float nx, float ny, float c){
        int o = 0;
        for(int i = 0; i < m && o < 94; i++){
            int j = i + 1 == m ? 0 : i + 1;
            float x0 = ax[i], y0 = ay[i], x1 = ax[j], y1 = ay[j];
            float d0 = nx * x0 + ny * y0 - c, d1 = nx * x1 + ny * y1 - c;
            boolean in0 = d0 <= 0f, in1 = d1 <= 0f;
            if(in0){
                bx[o] = x0;
                by[o] = y0;
                o++;
            }
            if(in0 != in1){
                float t = d0 / (d0 - d1);
                bx[o] = x0 + (x1 - x0) * t;
                by[o] = y0 + (y1 - y0) * t;
                o++;
            }
        }
        float[] t = ax; ax = bx; bx = t;
        t = ay; ay = by; by = t;
        return o;
    }

    /** Площадь и центр многоугольника ax/ay (формула шнурка). Возвращает площадь, центр — в polyCx/polyCy. */
    static float polyCx, polyCy;
    static float polyArea(int m){
        float a = 0f, cx = 0f, cy = 0f;
        for(int i = 0; i < m; i++){
            int j = i + 1 == m ? 0 : i + 1;
            float cr = ax[i] * ay[j] - ax[j] * ay[i];
            a += cr;
            cx += (ax[i] + ax[j]) * cr;
            cy += (ay[i] + ay[j]) * cr;
        }
        a *= 0.5f;
        if(Math.abs(a) < 1e-4f){
            polyCx = ax[0];
            polyCy = ay[0];
            return 0f;
        }
        polyCx = cx / (6f * a);
        polyCy = cy / (6f * a);
        return Math.abs(a);
    }

    /** Точка внутри выпуклого многоугольника ax/ay (против часовой)? */
    static boolean inside(int m, float x, float y){
        for(int i = 0; i < m; i++){
            int j = i + 1 == m ? 0 : i + 1;
            if((ax[j] - ax[i]) * (y - ay[i]) - (ay[j] - ay[i]) * (x - ax[i]) < 0f) return false;
        }
        return true;
    }

    /** Готовый кусок i: ломаные края и запуск. */
    static void emit(int i, boolean big){
        int m = load(i);
        float pa = polyArea(m);
        if(pa < 0.05f) return;
        float gcx = polyCx, gcy = polyCy;
        float w = cw, h = ch;
        if(m > MAXV) m = simplify(m);

        //ломаные края: середина длинной стороны сдвигается поперёк (не дальше, чем позволяет расстояние до центра:
        //иначе треугольник веера вывернется). Не на каждой стороне — прямые грани разлома тоже нужны.
        int k = 0;
        float jag = Math.max(1.5f, cRb * 0.6f);
        for(int v = 0; v < m; v++){
            int u = v + 1 == m ? 0 : v + 1;
            jx[k] = ax[v];
            jy[k] = ay[v];
            k++;
            float ex = ax[u] - ax[v], ey = ay[u] - ay[v];
            float len = Mathf.len(ex, ey);
            int rest = m - 1 - v;
            //(в режиме capture края прямые: соседние детали собранного юнита должны смыкаться без щелей)
            if(capture == null && len > jag && k + 1 + rest <= MAXV && rand.chance(0.65f)){
                float nx = ey / len, ny = -ex / len;
                float dc = Math.abs((gcx - ax[v]) * nx + (gcy - ay[v]) * ny);
                float off = rand.range(Math.min(len * 0.16f, dc * 0.4f));
                float t = rand.random(0.3f, 0.7f);
                jx[k] = Mathf.clamp(ax[v] + ex * t + nx * off, -w / 2f, w / 2f);
                jy[k] = Mathf.clamp(ay[v] + ey * t + ny * off, -h / 2f, h / 2f);
                k++;
            }
        }
        spawn(k, gcx, gcy, plVx[i], plVy[i], plVis[i], big, false, plCell[i]);
    }

    /** Крошка: многоугольник ax/ay из 3–4 вершин (точки идут по кругу — веер от центра не выворачивается). */
    static void crumb(int m){
        float pa = polyArea(m);
        if(pa < 0.02f) return;
        float gcx = polyCx, gcy = polyCy;
        boolean cellHit = cellMask != null && alphaAt(cellMask, false, gcx / cw + 0.5f, gcy / ch + 0.5f) > 0.1f;
        for(int i = 0; i < m; i++){
            jx[i] = ax[i];
            jy[i] = ay[i];
        }
        spawn(m, gcx, gcy, gcx, gcy, pa, false, true, cellHit);
    }

    /** Слишком много вершин (почти не бывает): выбрасываем вершину у самой короткой стороны, пока не влезет. */
    static int simplify(int m){
        while(m > MAXV){
            int best = 0;
            float bl = Float.MAX_VALUE;
            for(int i = 0; i < m; i++){
                int j = i + 1 == m ? 0 : i + 1;
                float l = Mathf.dst2(ax[i], ay[i], ax[j], ay[j]);
                if(l < bl){
                    bl = l;
                    best = j;
                }
            }
            for(int i = best; i < m - 1; i++){
                ax[i] = ax[i + 1];
                ay[i] = ay[i + 1];
            }
            m--;
        }
        return m;
    }

    /**
     * Запуск куска: k вершин обода в jx/jy, центр веера (gcx, gcy), центр видимой части (px, py) — вокруг него вращение.
     * visArea — площадь видимой части (масса).
     */
    static void spawn(int k, float gcx, float gcy, float px, float py, float visArea, boolean big, boolean crumb, boolean cellHit){
        if(k < 3) return;
        Shard s;
        if(capture != null){
            //режим «только геометрия» (AssembleFx): кусок живёт сам по себе, в кольцо не попадает
            s = new Shard();
            capture.add(s);
        }else{
            s = ring[head];
            head = (head + 1) % cap;
            if(!s.active) alive++;
        }

        TextureRegion r = cr;
        float w = cw, h = ch;
        s.k = k;
        s.tex = r.texture;
        float radius = 0f;
        for(int m = 0; m <= k; m++){
            float x = m == 0 ? gcx : jx[m - 1], y = m == 0 ? gcy : jy[m - 1];
            s.lx[m] = x - px;
            s.ly[m] = y - py;
            //в атласе v — верх региона, v2 — низ (так их кладёт Draw.rect)
            s.u[m] = Mathf.lerp(r.u, r.u2, x / w + 0.5f);
            s.v[m] = Mathf.lerp(r.v2, r.v, y / h + 0.5f);
            if(m == 0){
                s.ex[0] = s.ey[0] = 0f;
            }else{
                float dx = x - gcx, dy = y - gcy, l = Mathf.len(dx, dy);
                s.ex[m] = l > 0.001f ? dx / l : 0f;
                s.ey[m] = l > 0.001f ? dy / l : 0f;
                radius = Math.max(radius, Mathf.len(s.lx[m], s.ly[m]));
            }
        }
        s.radius = radius;

        //цвет команды: кусок, обрезанный рамкой клетки (клетка меньше полной иконки, обе — по центру юнита).
        //Веер от того же центра: обрезка «звёздного» многоугольника выпуклой рамкой, содержащей центр, остаётся звёздной.
        boolean cell = cellHit && cellR != null && cTeam != null;
        if(cell){
            float hw = cellR.width * cellR.scl() / 2f, hh = cellR.height * cellR.scl() / 2f;
            cell = Math.abs(gcx) < hw - 0.01f && Math.abs(gcy) < hh - 0.01f;
            if(cell){
                for(int m = 0; m < k; m++){
                    ax[m] = jx[m];
                    ay[m] = jy[m];
                }
                int m2 = clip(k, 1f, 0f, hw);
                m2 = clip(m2, -1f, 0f, hw);
                m2 = clip(m2, 0f, 1f, hh);
                m2 = clip(m2, 0f, -1f, hh);
                cell = m2 >= 3 && m2 <= MAXV2;
                if(cell){
                    s.k2 = m2;
                    s.tex2 = cellR.texture;
                    for(int m = 0; m <= m2; m++){
                        float x = m == 0 ? gcx : ax[m - 1], y = m == 0 ? gcy : ay[m - 1];
                        s.lx2[m] = x - px;
                        s.ly2[m] = y - py;
                        s.u2[m] = Mathf.lerp(cellR.u, cellR.u2, Mathf.clamp(x / (2f * hw) + 0.5f));
                        s.v2[m] = Mathf.lerp(cellR.v2, cellR.v, Mathf.clamp(y / (2f * hh) + 0.5f));
                    }
                }
            }
        }
        s.cell = cell;
        if(!cell) s.tex2 = null;

        //положение центра в мире: повернуть вместе с исходным спрайтом
        float ox = px * cCos - py * cSin, oy = px * cSin + py * cCos;
        s.x = ccx + ox;
        s.y = ccy + oy;
        s.rot = cRot;

        //масса: тяжёлые летят ближе и ниже, медленнее крутятся; остов почти не двигается
        float rel = Mathf.clamp(Mathf.sqrt(visArea / Math.max(cAvgArea, 0.01f)), 0.12f, 3f);
        float massK = 1f / (0.45f + 0.55f * rel);
        float hull = big ? 0.3f : 1f;
        s.rel = rel;
        s.massK = massK;
        s.big = big;
        s.crumb = crumb;
        s.size = Mathf.sqrt(visArea);

        Style st = cur;
        float dist = Mathf.len(ox, oy), maxDist = Math.max(cMaxDist, 0.5f);
        float df = Mathf.clamp(dist / maxDist);
        float ang = (dist < 0.01f ? rand.random(360f) : Mathf.angle(ox, oy)) + rand.range(28f);
        float spd = cSpeed * rand.random(0.45f, 1f) * (0.55f + 0.45f * df) * massK * hull;
        s.vx = Mathf.cosDeg(ang) * spd + cBvx * 0.5f;
        s.vy = Mathf.sinDeg(ang) * spd + cBvy * 0.5f;
        if(st.push > 0f){
            //пробитие: куски уносит по линии выстрела, с разбросом силы — получается «веер» за юнитом
            float pp = st.push * rand.random(0.45f, 1.1f) * massK * (big ? 0.5f : 1f);
            s.vx += Mathf.cosDeg(st.pushAngle) * pp;
            s.vy += Mathf.sinDeg(st.pushAngle) * pp;
        }
        s.z = cZ0;
        s.vz = rand.random(0.7f, 2.2f) * (0.7f + cSpeed * 0.3f) * st.lift * Math.min(massK, 1.35f) * (big ? 0.35f : 1f);
        s.vrot = rand.range(9f) * (1.4f - df * 0.5f) * massK * (big ? 0.3f : 1f);
        //сопротивление воздуха: мелочь быстрее теряет скорость, но и стартует быстрее — в итоге летит дальше
        s.drag = 0.007f + 0.004f * massK;

        s.life = 0f;
        s.lifetime = cLife * rand.random(0.75f, 1.1f) * (crumb ? 0.6f : 1f);
        //жар: не все куски раскалены; ×0.55 — обычная смерть даёт оранжевый, взрыв жёлтый, плавление почти белый
        boolean lit = rand.chance(big ? 0.9f : 0.65f);
        float t0 = Math.min(1f, 0.55f * cHeat0 * rand.random(0.7f, 1f)) * (lit ? 1f : 0.3f);
        s.heat = s.heat0 = t0;
        //крупные остывают дольше
        s.heatDecay = 1f / (rand.random(90f, 160f) * st.heatLife * (0.6f + 0.45f * rel));
        s.shade = rand.random(0.74f, 0.95f);
        s.wear = rand.random(0.05f, 0.16f) * (st.ma > 0f ? 0.4f : 1f);
        s.tr = st.tr; s.tg = st.tg; s.tb = st.tb;
        s.mr = st.mr; s.mg = st.mg; s.mb = st.mb; s.ma = st.ma;
        s.hr = st.hr; s.hg = st.hg; s.hb = st.hb;
        if(cell){
            s.kr = cTeam.r;
            s.kg = cTeam.g;
            s.kb = cTeam.b;
        }
        s.slide = st.slide;
        s.landed = false;
        s.sinking = false;
        s.sink = 0f;
        s.active = true;
    }

    // ---------- физика ----------

    static void update(Shard s, float dt){
        if(!s.landed){
            s.vz -= gravity * dt;
            s.z += s.vz * dt;
            float drag = Math.max(0f, 1f - s.drag * dt);
            s.vx *= drag;
            s.vy *= drag;
            if(s.z <= 0f){
                s.z = 0f;
                float impact = -s.vz;
                Floor f = Vars.world.floorWorld(s.x, s.y);
                if(f != null && f.isLiquid){
                    //в жидкость не прыгаем, а тонем: гаснет жар и кусок уходит под воду
                    s.landed = true;
                    s.sinking = true;
                    s.heat = 0f;
                    s.vz = 0f;
                    s.vx *= 0.3f;
                    s.vy *= 0.3f;
                    Puffs.splash(s.x, s.y, f, Math.max(3f, s.size * 1.6f));
                }else{
                    if(f != null) touchdown(s, f, impact);
                    float rel = Math.min(s.rel, 2f);
                    if(impact > 0.5f){
                        //отскок: мелочь прыгает выше и теряет меньше скорости, тяжёлое — глухо падает
                        s.vz = impact * (0.42f - 0.12f * rel);
                        float keep = 0.66f - 0.1f * rel;
                        s.vx *= keep;
                        s.vy *= keep;
                        s.vrot = s.vrot * 0.5f + rand.range(5f) * s.massK;
                    }else{
                        s.vz = 0f;
                        s.landed = true;
                    }
                }
            }
        }else{
            //лежит: тормозит трением; мелочь проскальзывает дальше, тяжёлое встаёт сразу
            float fr = Math.max(0f, 1f - (0.1f + 0.1f * Math.min(s.rel, 2.5f)) / s.slide * dt);
            s.vx *= fr;
            s.vy *= fr;
            s.vrot *= fr;
            //в жидкости тонет быстро (было 45 тиков — просили быстрее)
            if(s.sinking) s.sink += dt / Props.sinkTicks;
        }

        s.x += s.vx * dt;
        s.y += s.vy * dt;
        s.rot += s.vrot * dt;
        s.heat = Math.max(0f, s.heat - s.heatDecay * dt);
        //крупный горячий обломок дымит
        if(s.rel > 1.25f && s.heat > 0.2f && !s.sinking && rand.chance(0.05f * s.heat * dt)){
            Puffs.debrisSmoke(s.x, s.y, s.size, s.heat);
        }
        s.life += dt;
        if(s.life >= s.lifetime || s.sink >= 1f){
            s.active = false;
            alive--;
        }
    }

    /** Удар о землю: пыль цвета пола от средних и крупных, искры от горячих. */
    static void touchdown(Shard s, Floor f, float impact){
        float force = impact * (0.6f + 0.4f * Math.min(s.rel, 2.5f));
        if(!s.crumb && force > 0.55f && rand.chance(0.35f + 0.45f * Mathf.clamp(s.rel - 0.6f))){
            Puffs.floorColor(f, tmpC);
            Puffs.dust(s.x, s.y, Mathf.angle(s.vx, s.vy), 1, tmpC, Math.min(0.55f, 0.22f * force));
        }
        if(s.heat > 0.3f && impact > 0.8f && rand.chance(0.6f)){
            for(int i = 0, n = rand.random(1, 2); i < n; i++){
                Puffs.spark(s.x, s.y, rand.random(360f), rand.random(0.6f, 1.4f), rand.random(8f, 14f));
            }
        }
    }

    // ---------- отрисовка ----------

    /** Цвет жара по температуре t (0..1): тёмно-красный → цвет стиля → жёлтый → почти белый. Холодный «жар» (разряд) только гаснет. */
    static Color heatColor(Shard s, float t, Color out){
        if(s.hr >= s.hg && s.hr >= s.hb){
            if(t < 0.3f) return lerp(out, 0.45f, 0.05f, 0.02f, s.hr, s.hg, s.hb, t / 0.3f);
            if(t < 0.65f) return lerp(out, s.hr, s.hg, s.hb, 1f, 0.82f, 0.38f, (t - 0.3f) / 0.35f);
            return lerp(out, 1f, 0.82f, 0.38f, 1f, 0.97f, 0.86f, (t - 0.65f) / 0.35f);
        }
        float k = 0.55f + 0.45f * t;
        return out.set(s.hr * k, s.hg * k, s.hb * k, 1f);
    }

    static Color lerp(Color out, float r0, float g0, float b0, float r1, float g1, float b1, float t){
        return out.set(r0 + (r1 - r0) * t, g0 + (g1 - g0) * t, b0 + (b1 - b0) * t, 1f);
    }

    static void draw(){
        if(alive <= 0) return;
        //без мастер-ключа (F2) куски не рисуем, но и не копим: пусть доживают невидимо
        boolean show = FxSettings.on();
        float dt = Vars.state.isPaused() ? 0f : Time.delta;

        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(64f);
        boolean lights = Vars.state.rules.lighting;
        float outlineMix = Color.toFloatBits(olR, olG, olB, 1f);
        float white = Color.toFloatBits(1f, 1f, 1f, 1f);

        for(int i = 0; i < cap; i++){
            Shard s = ring[i];
            if(!s.active) continue;
            if(dt > 0f) update(s, dt);
            if(!s.active || !show || !view.contains(s.x, s.y)) continue;

            float fade = Mathf.clamp((s.lifetime - s.life) / 45f) * (1f - Mathf.clamp(s.sink));
            if(fade <= 0.001f) continue;
            float scale = 1f + s.z / 45f;
            float layer = s.landed ? zGround : zAir;

            //тень: тёмная копия, тем дальше и прозрачнее, чем выше кусок
            float sh = 0.8f + s.z * 0.55f;
            float shadow = Color.toFloatBits(0f, 0f, 0f, 0.4f * fade / (1f + s.z * 0.04f));
            Draw.z(layer - 0.01f);
            fan(s, false, s.x - sh, s.y - sh, 1f, 0f, shadow, shadow, Color.clearFloatBits, 0f, 0f, 0f);

            //подмес к телу: копоть (износ + обугливание по мере остывания) → стиль (иней, сок) → жар
            float mr = sootR, mg = sootG, mb = sootB;
            //(черновик 0.4.1 с копотью до 0.7 давал почти чёрные остывшие куски — металл должен читаться)
            float ma = Math.min(0.55f, s.wear + 0.35f * Math.max(0f, s.heat0 - s.heat));
            if(s.ma > 0f){
                float k = s.ma / (s.ma + ma);
                mr += (s.mr - mr) * k; mg += (s.mg - mg) * k; mb += (s.mb - mb) * k;
                ma = Math.max(ma, s.ma);
            }
            if(s.heat > 0.01f){
                float ha = Math.min(0.9f, s.heat * 1.1f);
                heatColor(s, s.heat, heatC);
                float k = ha / (ha + ma);
                mr += (heatC.r - mr) * k; mg += (heatC.g - mg) * k; mb += (heatC.b - mb) * k;
                ma = Math.max(ma, ha);
            }
            float mix = Color.toFloatBits(mr, mg, mb, ma);
            float br = Math.min(1f, s.shade * s.tr), bg = Math.min(1f, s.shade * s.tg), bb = Math.min(1f, s.shade * s.tb);

            //смаз в полёте: задняя половина растянута против скорости, полупрозрачно, под телом
            if(!s.landed){
                float spd = Mathf.len(s.vx, s.vy);
                if(spd > 1.1f){
                    float smear = Math.min(2.5f, (spd - 1.1f) * 1.6f / Math.max(1f, s.radius));
                    Draw.z(layer - 0.002f);
                    float gc = Color.toFloatBits(br, bg, bb, 0.4f * fade * Math.min(1f, spd - 1.1f));
                    fan(s, false, s.x, s.y, scale, 0f, gc, gc, mix, smear, s.vx / spd, s.vy / spd);
                }
            }

            //обводка + торец: тёмная копия, чуть раздвинутая наружу и сдвинутая вниз — у куска появляется толщина
            //(0.45 раздвижки в 0.4.1-черновике давали толстый ободок — куски походили на камешки)
            Draw.z(layer - 0.004f);
            float oc = Color.toFloatBits(1f, 1f, 1f, fade);
            fan(s, false, s.x + 0.12f * scale, s.y - 0.42f * scale, scale, 0.28f, oc, oc, outlineMix, 0f, 0f, 0f);

            //сам кусок
            Draw.z(layer);
            float body = Color.toFloatBits(br, bg, bb, fade);
            fan(s, false, s.x, s.y, scale, 0f, body, body, mix, 0f, 0f, 0f);

            //цветные вставки — цветом команды погибшего, так же загрязнённые и подсвеченные жаром
            if(s.cell){
                Draw.z(layer + 0.001f);
                float kc = Color.toFloatBits(Math.min(1f, s.kr * br * 0.95f), Math.min(1f, s.kg * bg * 0.95f), Math.min(1f, s.kb * bb * 0.95f), fade);
                fan(s, true, s.x, s.y, scale, 0f, kc, kc, mix, 0f, 0f, 0f);
            }

            //жар: аддитивная копия, края ярче середины (у раскалённого — почти ровно); в воздухе — в слое свечения (bloom)
            if(s.heat > 0.02f){
                heatColor(s, s.heat, heatC);
                float ra = Math.min(1f, s.heat * 0.95f) * fade;
                float t = Mathf.clamp((s.heat - 0.55f) / 0.4f);
                float ca = ra * (0.18f + 0.82f * t * t * (3f - 2f * t));
                Draw.z(s.landed ? zGround + 0.01f : zHeat);
                Draw.blend(Blending.additive);
                fan(s, false, s.x, s.y, scale, 0f,
                    Color.toFloatBits(heatC.r, heatC.g, heatC.b, ca), Color.toFloatBits(heatC.r, heatC.g, heatC.b, ra), white, 0f, 0f, 0f);
                Draw.blend();

                //ночью каждый третий горячий кусок ещё и подсвечивает землю вокруг
                if(lights && s.heat > 0.25f && (i % 3) == 0){
                    Drawf.light(s.x, s.y, 16f * s.heat * scale * (0.7f + 0.3f * Math.min(s.rel, 2f)), lightColor.set(heatC), 0.7f * s.heat * fade);
                }
            }
        }

        Draw.z(z);
    }

    /**
     * Кусок веером от вершины 0 (центр): квады (0, i, i+1, i+2). SpriteBatch режет квад на треугольники (0,1,2) и (2,3,0) —
     * ровно два соседних треугольника веера, поэтому годится любой многоугольник, «видимый» из центра (не только выпуклый).
     * overlay — наложение цвета команды (обрезанный многоугольник и uv клетки); grow — раздвинуть обод наружу (обводка);
     * smear — растянуть заднюю половину против направления (dx, dy) (смаз).
     */
    static void fan(Shard s, boolean overlay, float x, float y, float scale, float grow,
                    float cCenter, float cRim, float mix, float smear, float dx, float dy){
        int k = overlay ? s.k2 : s.k;
        float[] lxs = overlay ? s.lx2 : s.lx, lys = overlay ? s.ly2 : s.ly, uu = overlay ? s.u2 : s.u, vv = overlay ? s.v2 : s.v;
        Texture tex = overlay ? s.tex2 : s.tex;
        float cos = Mathf.cosDeg(s.rot) * scale, sin = Mathf.sinDeg(s.rot) * scale;
        for(int m = 0; m <= k; m++){
            float lx = lxs[m], ly = lys[m];
            if(grow != 0f && !overlay){
                lx += s.ex[m] * grow;
                ly += s.ey[m] * grow;
            }
            float rx = lx * cos - ly * sin, ry = lx * sin + ly * cos;
            if(smear > 0f){
                float t = rx * dx + ry * dy;
                if(t < 0f){
                    rx += dx * t * smear;
                    ry += dy * t * smear;
                }
            }
            wx[m] = x + rx;
            wy[m] = y + ry;
        }
        for(int i = 1; i <= k; i += 2){
            int b, c;
            if(i == k){
                b = 1;
                c = 1;
            }else{
                b = i + 1;
                c = i + 2 > k ? 1 : i + 2;
            }
            vert(0, 0, cCenter, mix, uu, vv);
            vert(1, i, cRim, mix, uu, vv);
            vert(2, b, cRim, mix, uu, vv);
            vert(3, c, cRim, mix, uu, vv);
            Draw.vert(tex, verts, 0, 24);
        }
    }

    /** Рабочие массивы обрезки треугольника полуплоскостью: до 4 вершин (x, y, u, v). */
    private static final float[] clx = new float[4], cly = new float[4], clu = new float[4], clv = new float[4];

    /**
     * Как fan (один цвет на весь кусок), но рисуется только та часть, что лежит по «положительную» сторону
     * прямой мира: px*nx + py*ny >= d. Нужно, чтобы деталь вылезала из блока: внутри блока видна одна половина (под крышкой),
     * снаружи — другая, а шов ровно по грани. Каждый треугольник веера (0,i,b) и (b,c,0) режется отдельно, uv — интерполяцией.
     */
    static void fanClip(Shard s, boolean overlay, float x, float y, float scale, float grow, float color, float mix,
                        float nx, float ny, float d){
        int k = overlay ? s.k2 : s.k;
        float[] lxs = overlay ? s.lx2 : s.lx, lys = overlay ? s.ly2 : s.ly, uu = overlay ? s.u2 : s.u, vv = overlay ? s.v2 : s.v;
        Texture tex = overlay ? s.tex2 : s.tex;
        float cos = Mathf.cosDeg(s.rot) * scale, sin = Mathf.sinDeg(s.rot) * scale;
        for(int m = 0; m <= k; m++){
            float lx = lxs[m], ly = lys[m];
            if(grow != 0f && !overlay){
                lx += s.ex[m] * grow;
                ly += s.ey[m] * grow;
            }
            wx[m] = x + lx * cos - ly * sin;
            wy[m] = y + lx * sin + ly * cos;
        }
        for(int i = 1; i <= k; i += 2){
            int b, c;
            if(i == k){
                b = 1;
                c = 1;
            }else{
                b = i + 1;
                c = i + 2 > k ? 1 : i + 2;
            }
            clipTri(tex, 0, i, b, uu, vv, color, mix, nx, ny, d);
            if(c != b) clipTri(tex, b, c, 0, uu, vv, color, mix, nx, ny, d);
        }
    }

    private static void clipTri(Texture tex, int a, int b, int c, float[] uu, float[] vv, float color, float mix,
                                float nx, float ny, float d){
        int n = 0;
        for(int e = 0; e < 3; e++){
            int p = e == 0 ? a : e == 1 ? b : c, q = e == 0 ? b : e == 1 ? c : a;
            float sp = wx[p] * nx + wy[p] * ny - d, sq = wx[q] * nx + wy[q] * ny - d;
            if(sp >= 0f){
                clx[n] = wx[p];
                cly[n] = wy[p];
                clu[n] = uu[p];
                clv[n] = vv[p];
                n++;
            }
            if((sp >= 0f) != (sq >= 0f)){
                float f = sp / (sp - sq);
                clx[n] = wx[p] + (wx[q] - wx[p]) * f;
                cly[n] = wy[p] + (wy[q] - wy[p]) * f;
                clu[n] = uu[p] + (uu[q] - uu[p]) * f;
                clv[n] = vv[p] + (vv[q] - vv[p]) * f;
                n++;
            }
        }
        if(n < 3) return;
        for(int j = 1; j + 1 < n; j++){
            for(int v4 = 0; v4 < 4; v4++){
                int o = v4 * 6, id = v4 == 0 ? 0 : v4 == 1 ? j : j + 1;
                verts[o] = clx[id];
                verts[o + 1] = cly[id];
                verts[o + 2] = color;
                verts[o + 3] = clu[id];
                verts[o + 4] = clv[id];
                verts[o + 5] = mix;
            }
            Draw.vert(tex, verts, 0, 24);
        }
    }

    static void vert(int slot, int m, float color, float mix, float[] uu, float[] vv){
        int o = slot * 6;
        verts[o] = wx[m];
        verts[o + 1] = wy[m];
        verts[o + 2] = color;
        verts[o + 3] = uu[m];
        verts[o + 4] = vv[m];
        verts[o + 5] = mix;
    }
}
