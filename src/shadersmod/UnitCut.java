package shadersmod;

import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.struct.FloatSeq;
import arc.struct.Seq;
import mindustry.type.UnitType;
import mindustry.type.Weapon;

/**
 * Нарезка юнита на ровные прямоугольные детали для сборки на заводе: корпус режется по провалам силуэта,
 * каждое оружие — отдельная деталь, у каждого типа юнита свой рисунок разреза.
 *
 * Пикселей атласа в игре нет (см. IconMask), поэтому деталь — это прямоугольник иконки (uv-обрезка fullIcon), а не вырезанный
 * контур: прозрачное внутри прямоугольника ничего не рисует. Работает по маске 32×32 из IconMask:
 *  1. Прямоугольники оружия берутся из самих спрайтов оружия (позиция, размер, baseRotation) — это настоящие границы деталей.
 *  2. Разрезы идут только прямыми линиями (гильотина): сперва по краям оружия, чтобы выделить каждое в отдельную деталь
 *     (линия не может пройти сквозь другое оружие и не должна оставлять мелкие обрезки корпуса), затем корпус
 *     режется по самым узким местам силуэта — там, где шов проходит по минимуму закрашенного.
 *  3. Куски не перекрываются и вместе дают ровно исходную иконку: собранный юнит неотличим от настоящего.
 * Если маски нет или разрез не вышел — null, и AssembleFx режет по-старому (осколками).
 */
final class UnitCut{
    static final int R = IconMask.R;
    /** Альфа клетки маски, с которой она считается «закрашенной» (для площадей и шва), и с которой вообще не пуста. */
    static final int SOLID = 70, ANY = 3;

    /** Рабочие поля одного вызова (рисуем и режем только в главном потоке). */
    static byte[] mask;
    static final int[] sum = new int[(R + 1) * (R + 1)];
    static int total;
    static float sliver;

    /** Прямоугольник клеток [x0,x1)×[y0,y1) — деталь; weapon — внутри есть оружие. */
    static final class Leaf{
        int x0, y0, x1, y1, area;
        boolean weapon, done;

        Leaf(int x0, int y0, int x1, int y1, boolean weapon){
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.weapon = weapon;
        }
    }

    private UnitCut(){}

    static int a(int i, int j){
        return mask[j * R + i] & 0xff;
    }

    static boolean solid(int i, int j){
        return a(i, j) >= SOLID;
    }

    /** Число закрашенных клеток в [x0,x1)×[y0,y1). */
    static int area(int x0, int y0, int x1, int y1){
        if(x1 <= x0 || y1 <= y0) return 0;
        int w = R + 1;
        return sum[y1 * w + x1] - sum[y0 * w + x1] - sum[y1 * w + x0] + sum[y0 * w + x0];
    }

    /** Ужать прямоугольник до непустого (с запасом в клетку на то, что маска 32×32 могла пропустить). null — пусто. */
    static Leaf trim(int x0, int y0, int x1, int y1, boolean weapon){
        int minX = R, minY = R, maxX = -1, maxY = -1;
        for(int j = y0; j < y1; j++){
            for(int i = x0; i < x1; i++){
                if(a(i, j) < ANY) continue;
                if(i < minX) minX = i;
                if(i > maxX) maxX = i;
                if(j < minY) minY = j;
                if(j > maxY) maxY = j;
            }
        }
        if(maxX < 0) return null;
        Leaf l = new Leaf(Math.max(x0, minX - 1), Math.max(y0, minY - 1), Math.min(x1, maxX + 2), Math.min(y1, maxY + 2), weapon);
        l.area = area(l.x0, l.y0, l.x1, l.y1);
        return l;
    }

    // ---------- оружие ----------

    /** Прямоугольники оружия в клетках маски: [x0,y0,x1,y1]. Слившиеся/слишком большие/невидимые отбрасываются. */
    static Seq<int[]> weaponRects(UnitType t, float w, float h){
        Seq<int[]> out = new Seq<>();
        for(Weapon wp : t.weapons){
            TextureRegion wr = wp.region;
            if(wr == null || !wr.found()) continue;
            float ww = wr.width * wr.scl(), wh = wr.height * wr.scl();
            if(wp.baseRotation != 0f){
                float c = Math.abs(Mathf.cosDeg(wp.baseRotation)), s = Math.abs(Mathf.sinDeg(wp.baseRotation));
                float nw = ww * c + wh * s, nh = ww * s + wh * c;
                ww = nw;
                wh = nh;
            }
            int x0 = Mathf.clamp((int)Math.floor((wp.x - ww / 2f) / w * R + R / 2f + 0.01f), 0, R);
            int x1 = Mathf.clamp((int)Math.ceil((wp.x + ww / 2f) / w * R + R / 2f - 0.01f), 0, R);
            int y0 = Mathf.clamp((int)Math.floor((wp.y - wh / 2f) / h * R + R / 2f + 0.01f), 0, R);
            int y1 = Mathf.clamp((int)Math.ceil((wp.y + wh / 2f) / h * R + R / 2f - 0.01f), 0, R);
            if(x1 <= x0 || y1 <= y0) continue;
            int ar = area(x0, y0, x1, y1);
            //почти ничего не закрашено (оружие спрятано под корпусом) или оно и есть весь юнит — деталью не делаем
            //тонкая щепка (мелкий ствол) отдельной деталью смотрится мусором — остаётся в корпусе
            if(Math.min(x1 - x0, y1 - y0) < 3 || ar < Math.max(4, total / 40) || ar > total * 0.6f) continue;
            out.add(new int[]{x0, y0, x1, y1});
        }
        //пересекающиеся (зеркальные пары у центральной оси, спаренные стволы) сливаем в одну деталь
        boolean merged = true;
        while(merged){
            merged = false;
            outer:
            for(int i = 0; i < out.size; i++){
                for(int j = i + 1; j < out.size; j++){
                    int[] p = out.get(i), q = out.get(j);
                    if(p[0] < q[2] && q[0] < p[2] && p[1] < q[3] && q[1] < p[3]){
                        p[0] = Math.min(p[0], q[0]);
                        p[1] = Math.min(p[1], q[1]);
                        p[2] = Math.max(p[2], q[2]);
                        p[3] = Math.max(p[3], q[3]);
                        out.remove(j);
                        merged = true;
                        break outer;
                    }
                }
            }
        }
        //слитая в кучу (ноги-пушки паука) — это уже не оружие, а полкорпуса: режем как корпус
        for(int i = out.size - 1; i >= 0; i--){
            int[] r = out.get(i);
            if(area(r[0], r[1], r[2], r[3]) > total * 0.45f) out.remove(i);
        }
        return out;
    }

    /** Линия разреза: вертикальная (x = c, между столбцами c-1 и c) или горизонтальная. */
    static final class Line{
        boolean vertical;
        int c;
        float cost;
    }

    /** Закрашенных клеток, через которые идёт шов линии в пределах [x0,x1)×[y0,y1). */
    static int seam(boolean vertical, int c, int x0, int y0, int x1, int y1){
        int n = 0;
        if(vertical){
            for(int j = y0; j < y1; j++) if(solid(c - 1, j) && solid(c, j)) n++;
        }else{
            for(int i = x0; i < x1; i++) if(solid(i, c - 1) && solid(i, c)) n++;
        }
        return n;
    }

    static int weaponsIn(Seq<int[]> ws, int x0, int y0, int x1, int y1){
        int n = 0;
        for(int[] r : ws) if(r[0] < x1 && x0 < r[2] && r[1] < y1 && y0 < r[3]) n++;
        return n;
    }

    /** Проходит ли линия сквозь внутренность какого-нибудь оружия. */
    static boolean crosses(Seq<int[]> ws, boolean vertical, int c){
        for(int[] r : ws){
            if(vertical ? (r[0] < c && c < r[2]) : (r[1] < c && c < r[3])) return true;
        }
        return false;
    }

    /**
     * Оценить линию для прямоугольника b: сколько корпуса она режет (шов) и не отхватывает ли мелкую щепку без оружия.
     * Меньше — лучше; Float.MAX_VALUE — линия негодна.
     */
    static float score(Leaf b, Seq<int[]> ws, boolean vertical, int c, boolean forWeapon){
        int a1, a2;
        int span;
        if(vertical){
            a1 = area(b.x0, b.y0, c, b.y1);
            a2 = area(c, b.y0, b.x1, b.y1);
            span = b.y1 - b.y0;
        }else{
            a1 = area(b.x0, b.y0, b.x1, c);
            a2 = area(b.x0, c, b.x1, b.y1);
            span = b.x1 - b.x0;
        }
        if(a1 <= 0 || a2 <= 0) return Float.MAX_VALUE;
        int w1 = vertical ? weaponsIn(ws, b.x0, b.y0, c, b.y1) : weaponsIn(ws, b.x0, b.y0, b.x1, c);
        int w2 = vertical ? weaponsIn(ws, c, b.y0, b.x1, b.y1) : weaponsIn(ws, b.x0, c, b.x1, b.y1);
        if((a1 < sliver && w1 == 0) || (a2 < sliver && w2 == 0)) return Float.MAX_VALUE;
        float seam = seam(vertical, c, b.x0, b.y0, b.x1, b.y1) / (float)Math.max(1, span);
        if(forWeapon){
            //нужно, чтобы линия отделяла оружие от чего-то ещё: оба куска с оружием лучше, чем оружие и пустой корпус
            return seam - (w1 > 0 && w2 > 0 ? 0.1f : 0f);
        }
        float imb = Math.abs(a1 - a2) / (float)(a1 + a2);
        //режем поперёк длинной стороны: корпус делится на «нос / середина / корма», а не на длинные ленты
        boolean longSide = vertical ? (b.x1 - b.x0) >= (b.y1 - b.y0) : (b.y1 - b.y0) >= (b.x1 - b.x0);
        return seam + 0.2f * imb + (longSide ? -0.1f : 0.35f);
    }

    /** Разрезать b по краям оружия, пока в каждой детали не останется ≤ 1 оружия. */
    static void splitWeapons(int x0, int y0, int x1, int y1, Seq<int[]> ws, Seq<Leaf> out, int depth){
        Leaf b = trim(x0, y0, x1, y1, false);
        if(b == null) return;
        Seq<int[]> in = new Seq<>();
        for(int[] r : ws) if(r[0] < b.x1 && b.x0 < r[2] && r[1] < b.y1 && b.y0 < r[3]) in.add(r);
        if(in.size == 0){
            out.add(b);
            return;
        }
        if(depth > 24){
            out.add(b);
            return;
        }
        //одно оружие, и оно закрывает всю деталь — готово
        if(in.size == 1){
            int[] r = in.first();
            if(r[0] <= b.x0 && r[1] <= b.y0 && r[2] >= b.x1 && r[3] >= b.y1){
                b.weapon = true;
                out.add(b);
                return;
            }
        }
        Line best = null;
        for(int[] r : in){
            for(int e = 0; e < 4; e++){
                boolean vertical = e < 2;
                int c = e == 0 ? r[0] : e == 1 ? r[2] : e == 2 ? r[1] : r[3];
                if(vertical ? (c <= b.x0 || c >= b.x1) : (c <= b.y0 || c >= b.y1)) continue;
                if(crosses(in, vertical, c)) continue;
                float s = score(b, in, vertical, c, true);
                if(s == Float.MAX_VALUE) continue;
                if(best == null || s < best.cost){
                    if(best == null) best = new Line();
                    best.vertical = vertical;
                    best.c = c;
                    best.cost = s;
                }
            }
        }
        if(best == null){
            if(in.size >= 2){
                //ни одна линия не развела оружие — считаем ближайшую пару одной деталью и пробуем снова
                int bi = 0, bj = 1;
                int bestA = Integer.MAX_VALUE;
                for(int i = 0; i < in.size; i++){
                    for(int j = i + 1; j < in.size; j++){
                        int[] p = in.get(i), q = in.get(j);
                        int ar = (Math.max(p[2], q[2]) - Math.min(p[0], q[0])) * (Math.max(p[3], q[3]) - Math.min(p[1], q[1]));
                        if(ar < bestA){
                            bestA = ar;
                            bi = i;
                            bj = j;
                        }
                    }
                }
                int[] p = in.get(bi), q = in.get(bj);
                int[] u = {Math.min(p[0], q[0]), Math.min(p[1], q[1]), Math.max(p[2], q[2]), Math.max(p[3], q[3])};
                Seq<int[]> ws2 = new Seq<>();
                for(int[] r : ws) if(r != p && r != q) ws2.add(r);
                ws2.add(u);
                splitWeapons(x0, y0, x1, y1, ws2, out, depth + 1);
            }else{
                out.add(b);
            }
            return;
        }
        if(best.vertical){
            splitWeapons(b.x0, b.y0, best.c, b.y1, ws, out, depth + 1);
            splitWeapons(best.c, b.y0, b.x1, b.y1, ws, out, depth + 1);
        }else{
            splitWeapons(b.x0, b.y0, b.x1, best.c, ws, out, depth + 1);
            splitWeapons(b.x0, best.c, b.x1, b.y1, ws, out, depth + 1);
        }
    }

    // ---------- корпус ----------

    /** Лучший разрез корпуса l; null — нет подходящего. */
    static Line hullCut(Leaf l){
        int w = l.x1 - l.x0, h = l.y1 - l.y0;
        Line best = null;
        for(int e = 0; e < 2; e++){
            boolean vertical = e == 0;
            int len = vertical ? w : h;
            int margin = Math.max(3, (int)Math.ceil(len * 0.25f));
            int lo = (vertical ? l.x0 : l.y0) + margin, hi = (vertical ? l.x1 : l.y1) - margin;
            for(int c = lo; c <= hi; c++){
                float s = score(l, EMPTY, vertical, c, false);
                if(s == Float.MAX_VALUE) continue;
                if(best == null || s < best.cost){
                    if(best == null) best = new Line();
                    best.vertical = vertical;
                    best.c = c;
                    best.cost = s;
                }
            }
        }
        return best != null && best.cost <= 1.35f ? best : null;
    }

    static final Seq<int[]> EMPTY = new Seq<>();

    // ---------- сборка ----------

    /** Нарезать тип юнита. null — не вышло (нет маски/иконки). */
    static AssembleFx.Cut build(UnitType t){
        TextureRegion r = t.fullIcon;
        if(r == null || !r.found()) return null;
        mask = IconMask.get(r);
        if(mask == null) return null;

        int w1 = R + 1;
        for(int j = 0; j < R; j++){
            int row = 0;
            for(int i = 0; i < R; i++){
                if(solid(i, j)) row++;
                sum[(j + 1) * w1 + i + 1] = sum[j * w1 + i + 1] + row;
            }
        }
        total = area(0, 0, R, R);
        if(total < 6) return null;
        sliver = Math.max(2f, total * 0.03f);

        float w = r.width * r.scl(), h = r.height * r.scl();
        Seq<int[]> ws = weaponRects(t, w, h);
        Seq<Leaf> leaves = new Seq<>();
        splitWeapons(0, 0, R, R, ws, leaves, 0);
        if(leaves.size == 0) return null;

        int weaponLeaves = 0;
        for(Leaf l : leaves) if(l.weapon) weaponLeaves++;
        //деталей корпуса: больше у крупных юнитов и у тех, у кого оружия нет (иначе собирать нечего)
        int hullTarget = Mathf.clamp(Math.round(1.8f + t.hitSize * 0.09f), 2, 5) + (weaponLeaves == 0 ? 1 : 0);
        int hull = leaves.size - weaponLeaves;
        while(hull < hullTarget){
            Leaf pick = null;
            Line pickLine = null;
            for(Leaf l : leaves){
                if(l.weapon || l.done) continue;
                Line ln = hullCut(l);
                if(ln == null){
                    l.done = true;
                    continue;
                }
                //сперва самые крупные детали
                if(pick == null || l.area > pick.area){
                    pick = l;
                    pickLine = ln;
                }
            }
            if(pick == null) break;
            leaves.remove(pick);
            int c = pickLine.c;
            //юнит почти всегда симметричен: вертикальный разрез дублируем зеркально, получаются «крыло | фюзеляж | крыло»
            int mc = R - c;
            boolean sym = pickLine.vertical && Math.abs(pick.x0 + pick.x1 - R) <= 2;
            boolean mirror = sym && Math.abs(mc - c) >= 6;
            //два шва рядом дали бы тонкую полоску посередине — вместо них один шов по оси симметрии
            if(sym && !mirror) c = (pick.x0 + pick.x1) / 2;
            int lo = Math.min(c, mc), hi = Math.max(c, mc);
            if(mirror && (area(pick.x0, pick.y0, lo, pick.y1) < sliver || area(lo, pick.y0, hi, pick.y1) < sliver || area(hi, pick.y0, pick.x1, pick.y1) < sliver)) mirror = false;
            Leaf[] ns;
            if(mirror){
                ns = new Leaf[]{trim(pick.x0, pick.y0, lo, pick.y1, false), trim(lo, pick.y0, hi, pick.y1, false), trim(hi, pick.y0, pick.x1, pick.y1, false)};
            }else if(pickLine.vertical){
                ns = new Leaf[]{trim(pick.x0, pick.y0, c, pick.y1, false), trim(c, pick.y0, pick.x1, pick.y1, false)};
            }else{
                ns = new Leaf[]{trim(pick.x0, pick.y0, pick.x1, c, false), trim(pick.x0, c, pick.x1, pick.y1, false)};
            }
            for(Leaf nl : ns){
                if(nl != null){
                    leaves.add(nl);
                    hull++;
                }
            }
            hull--;
        }
        //слишком мелкие без оружия (щепки, оставшиеся после ужатия) в детали не берём: по площади их не видно
        for(int i = leaves.size - 1; i >= 0; i--){
            Leaf l = leaves.get(i);
            if(l.area <= 0) leaves.remove(i);
        }
        if(leaves.size < 2) return null;
        if(leaves.size > 20) return null;

        TextureRegion cellR = IconMask.cells.get(t);
        byte[] cellMask = cellR == null ? null : IconMask.cellMasks.get(t);

        int n = leaves.size;
        AssembleFx.Part[] ps = new AssembleFx.Part[n];
        float[] key = new float[n];
        float maxD = 0.001f;
        for(int i = 0; i < n; i++){
            AssembleFx.Part p = new AssembleFx.Part();
            Leaf l = leaves.get(i);
            p.s = shard(r, w, h, l, cellR, cellMask);
            p.lx = p.s.x;
            p.ly = p.s.y;
            p.size = p.s.size;
            ps[i] = p;
            maxD = Math.max(maxD, Mathf.len(p.lx, p.ly));
        }
        //очередь посадки: корпус от середины к краям, оружие — последним (его вешают на готовый корпус)
        for(int i = 0; i < n; i++) key[i] = Mathf.len(ps[i].lx, ps[i].ly) / maxD + (leaves.get(i).weapon ? 0.6f : 0f);
        for(int i = 1; i < n; i++){
            AssembleFx.Part p = ps[i];
            Leaf l = leaves.get(i);
            float k = key[i];
            int j = i - 1;
            while(j >= 0 && key[j] > k){
                ps[j + 1] = ps[j];
                key[j + 1] = key[j];
                leaves.set(j + 1, leaves.get(j));
                j--;
            }
            ps[j + 1] = p;
            key[j + 1] = k;
            leaves.set(j + 1, l);
        }
        for(int i = 0; i < n; i++) ps[i].rank = i;
        //швы: деталь привариваются к тем, что сели раньше неё (rank меньше)
        for(int i = 1; i < n; i++){
            FloatSeq sm = new FloatSeq();
            for(int j = 0; j < i; j++) seam(leaves.get(i), leaves.get(j), w, h, sm);
            if(sm.size > 0) ps[i].seams = sm.toArray();
        }

        AssembleFx.Cut c = new AssembleFx.Cut();
        c.w = w;
        c.h = h;
        c.parts = ps;
        return c;
    }

    /**
     * Шов между двумя соседними деталями: общая граница, вдоль которой с обеих сторон закрашено (по воздуху сварка не идёт).
     * Допуск в 2 клетки — обрезка по контуру оставляет между деталями щель. Отрезки (x1,y1,x2,y2) — в координатах иконки.
     */
    static void seam(Leaf p, Leaf q, float w, float h, FloatSeq out){
        //вертикальный шов: p справа от q или слева; горизонтальный — по y
        for(int pass = 0; pass < 2; pass++){
            boolean vert = pass == 0;
            int p0 = vert ? p.x0 : p.y0, p1 = vert ? p.x1 : p.y1, q0 = vert ? q.x0 : q.y0, q1 = vert ? q.x1 : q.y1;
            int lo = vert ? Math.max(p.y0, q.y0) : Math.max(p.x0, q.x0), hi = vert ? Math.min(p.y1, q.y1) : Math.min(p.x1, q.x1);
            if(hi - lo < 1) continue;
            int sideP, sideQ;   //клетки по обе стороны границы
            float line;
            if(Math.abs(p0 - q1) <= 2){
                sideP = p0;
                sideQ = q1 - 1;
                line = (p0 + q1) / 2f;
            }else if(Math.abs(q0 - p1) <= 2){
                sideP = p1 - 1;
                sideQ = q0;
                line = (q0 + p1) / 2f;
            }else continue;
            int runStart = -1;
            for(int k = lo; k <= hi; k++){
                boolean ok = k < hi && (vert ? solid(sideP, k) && solid(sideQ, k) : solid(k, sideP) && solid(k, sideQ));
                if(ok && runStart < 0) runStart = k;
                if(!ok && runStart >= 0){
                    if(vert) addSeg(out, line, runStart, line, k, w, h);
                    else addSeg(out, runStart, line, k, line, w, h);
                    runStart = -1;
                }
            }
        }
    }

    static void addSeg(FloatSeq out, float x1, float y1, float x2, float y2, float w, float h){
        out.add(((x1 / R) - 0.5f) * w, ((y1 / R) - 0.5f) * h, ((x2 / R) - 0.5f) * w, ((y2 / R) - 0.5f) * h);
    }

    /** Деталь-прямоугольник: веер из центра по четырём углам (формат Shards.fan), uv — из fullIcon, цвет команды — из клетки. */
    static Shards.Shard shard(TextureRegion r, float w, float h, Leaf l, TextureRegion cellR, byte[] cellMask){
        float ax0 = ((float)l.x0 / R - 0.5f) * w, ax1 = ((float)l.x1 / R - 0.5f) * w;
        float ay0 = ((float)l.y0 / R - 0.5f) * h, ay1 = ((float)l.y1 / R - 0.5f) * h;
        float gx = (ax0 + ax1) / 2f, gy = (ay0 + ay1) / 2f;
        float[] cx = {gx, ax0, ax1, ax1, ax0}, cy = {gy, ay0, ay0, ay1, ay1};

        Shards.Shard s = new Shards.Shard();
        s.k = 4;
        s.tex = r.texture;
        float radius = 0f;
        for(int m = 0; m <= 4; m++){
            s.lx[m] = cx[m] - gx;
            s.ly[m] = cy[m] - gy;
            //в атласе v — верх региона, v2 — низ (так их кладёт Draw.rect)
            s.u[m] = Mathf.lerp(r.u, r.u2, cx[m] / w + 0.5f);
            s.v[m] = Mathf.lerp(r.v2, r.v, cy[m] / h + 0.5f);
            if(m > 0){
                float len = Mathf.len(s.lx[m], s.ly[m]);
                s.ex[m] = len > 0.001f ? s.lx[m] / len : 0f;
                s.ey[m] = len > 0.001f ? s.ly[m] / len : 0f;
                radius = Math.max(radius, len);
            }
        }
        s.radius = radius;
        s.x = gx;
        s.y = gy;
        s.size = Mathf.sqrt(Math.max(1, l.area) * (w / R) * (h / R));

        if(cellR != null && cellMask != null){
            boolean hit = false;
            for(int j = l.y0; j < l.y1 && !hit; j++){
                for(int i = l.x0; i < l.x1; i++){
                    if((cellMask[j * R + i] & 0xff) > 25){
                        hit = true;
                        break;
                    }
                }
            }
            if(hit){
                //клетка меньше полной иконки (обе по центру юнита): наложение цвета команды — пересечение детали с рамкой клетки
                float hw = cellR.width * cellR.scl() / 2f, hh = cellR.height * cellR.scl() / 2f;
                float ix0 = Math.max(ax0, -hw), ix1 = Math.min(ax1, hw), iy0 = Math.max(ay0, -hh), iy1 = Math.min(ay1, hh);
                if(ix1 - ix0 > 0.01f && iy1 - iy0 > 0.01f){
                    float[] qx = {(ix0 + ix1) / 2f, ix0, ix1, ix1, ix0}, qy = {(iy0 + iy1) / 2f, iy0, iy0, iy1, iy1};
                    s.cell = true;
                    s.tex2 = cellR.texture;
                    s.k2 = 4;
                    for(int m = 0; m <= 4; m++){
                        s.lx2[m] = qx[m] - gx;
                        s.ly2[m] = qy[m] - gy;
                        s.u2[m] = Mathf.lerp(cellR.u, cellR.u2, Mathf.clamp(qx[m] / (2f * hw) + 0.5f));
                        s.v2[m] = Mathf.lerp(cellR.v2, cellR.v, Mathf.clamp(qy[m] / (2f * hh) + 0.5f));
                    }
                }
            }
        }
        return s;
    }
}
