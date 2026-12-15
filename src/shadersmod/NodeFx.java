package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.struct.IntMap;
import arc.util.Time;
import mindustry.Vars;
import mindustry.core.Renderer;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Team;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.world.Tile;
import mindustry.world.blocks.power.BeamNode;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.power.PowerGraph;
import mindustry.world.blocks.power.PowerNode;

/**
 * Лазеры силовых узлов Серпуло и лучи узлов Эрекира: связи «дышат» — вдоль линии нарастает и спадает мягкое свечение,
 * сердцевина вспыхивает чуть ярче, на концах свечение пульсирует в такт. Ванильный лазер не трогается — эффект кладётся
 * поверх, поэтому F5 (прозрачность лазеров), отдаление, чужие моды и свет лазера по ночам работают как раньше.
 * <p>
 * Частота и яркость дыхания идут от нагрузки сети (сколько энергии реально течёт), при нехватке оно рвётся и краснеет,
 * а с линии сыплются искры. Фаза чуть сдвинута вдоль течения энергии (от центра генераторов сети к центру потребителей),
 * так что гребень медленно ползёт по базе — это приближение, настоящего направления в игре нет.
 * Только картинка: на игру не влияет.
 */
final class NodeFx{
    /** Внутри окна свечения PostFx (там же, где искры): свечение получает bloom. Мягкие пятна — одним слоем, атласная сердцевина — выше на Grit.over. */
    static final float z = Layer.bullet + 0.3f;
    /** Лимит спрайтов за кадр: страховка от базы на тысячи узлов. */
    static final int maxSprites = 5000;
    /** Запас вокруг экрана: узел вне кадра может тянуть лазер в кадр (обычный — 6 клеток, большой — 15). */
    static final float reach = 130f;

    /** Вид эффекта: у Серпуло — тёплое электрическое свечение, у Эрекира — плазменное, чуть шире и медленнее дышит. */
    static final class Style{
        float widMul, speedMul, halo;
        float gr, gg, gb;
        /** Цвет при нехватке энергии. */
        float lr, lg, lb;
    }

    static final Style serpulo = new Style(), erekir = new Style();

    static{
        serpulo.widMul = 1f;
        serpulo.speedMul = 1f;
        serpulo.halo = 1f;
        serpulo.gr = 1f;
        serpulo.gg = 0.9f;
        serpulo.gb = 0.5f;
        serpulo.lr = 1f;
        serpulo.lg = 0.45f;
        serpulo.lb = 0.2f;

        erekir.widMul = 1.15f;
        erekir.speedMul = 1.1f;
        erekir.halo = 1.15f;
        erekir.gr = 1f;
        erekir.gg = 0.62f;
        erekir.gb = 0.36f;
        erekir.lr = 0.95f;
        erekir.lg = 0.3f;
        erekir.lb = 0.22f;
    }

    /** Память о сети (графе питания): нагрузка со сглаживанием, накопленная фаза дыхания, центры генераторов и потребителей. */
    static final class Net{
        long seen = -10, centers = -1000;
        float act, deficit, balance;
        boolean live;
        double dist;
        float ux, uy;
        boolean hasDir;
    }

    static final IntMap<Net> nets = new IntMap<>();
    static final Rect view = new Rect();
    static final Cons<Building> visit = NodeFx::visit;

    static long frame;
    static float amount, dt, ppu, lod, sweep;
    static int sprites, sparks;
    /** Сколько связей нарисовано в этом и прошлом кадре: густая сеть притушается, чтобы свечения не слились в сплошное пятно. */
    static int runs, runsPrev;
    static float denseK = 1f;
    static TextureRegion soft;

    private NodeFx(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> nets.clear());
        Events.on(ResetEvent.class, e -> nets.clear());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] node fx", t);
                nets.clear();
            }
        });
    }

    static void draw(){
        amount = Puffs.amount(FxSettings.nodes);
        if(amount <= 0f || Mathf.zero(Renderer.laserOpacity)) return;
        if(Vars.state.isMenu() || FireSmoke.blocksHidden()) return;
        ppu = Core.graphics.getWidth() / Core.camera.width;
        lod = Mathf.clamp((ppu - 0.3f) / 0.5f);
        if(lod < 0.02f) return;
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        frame++;
        sprites = 0;
        sparks = 0;
        runsPrev = runs;
        runs = 0;
        denseK = Mathf.clamp(Mathf.sqrt(70f / Math.max(1, runsPrev)), 0.3f, 1f);
        soft = Puffs.soft();

        float zPrev = Draw.z();
        Core.camera.bounds(view);
        view.grow(reach);
        Draw.z(z);
        Draw.blend(Blending.additive);
        for(TeamData data : Vars.state.teams.present){
            if(data.buildingTree != null) data.buildingTree.intersect(view, visit);
        }
        Draw.blend();
        Draw.reset();
        Draw.z(zPrev);

        sweep += dt;
        if(sweep > 600f){
            sweep = 0f;
            var it = nets.values();
            while(it.hasNext()){
                if(frame - it.next().seen > 1800) it.remove();
            }
        }
    }

    static void visit(Building b){
        if(sprites >= maxSprites) return;
        if(b instanceof PowerNode.PowerNodeBuild node){
            if(!b.isPayload() && b.team != Team.derelict && b.power != null && b.power.graph != null && !b.inFogTo(Vars.player.team())){
                power(node);
            }
        }else if(b instanceof BeamNode.BeamNodeBuild beam){
            if(b.team != Team.derelict && b.power != null && b.power.graph != null && !b.inFogTo(Vars.player.team())){
                beam(beam);
            }
        }
    }

    // ───────────────────────────── сеть ─────────────────────────────

    static Net net(PowerGraph g){
        Net n = nets.get(g.getID());
        if(n == null){
            n = new Net();
            nets.put(g.getID(), n);
        }
        if(n.seen == frame) return n;
        n.seen = frame;

        float produced = g.getLastPowerProduced(), needed = g.getLastPowerNeeded(), stored = g.getLastPowerStored();
        n.balance = g.getPowerBalance();
        n.live = produced > 0.0001f || stored > 0.5f;
        //сколько энергии течёт (в единицах за секунду): питаемся и от генераторов, и от аккумуляторов
        float flow = Math.min(produced + (stored > 0.5f ? needed : 0f), needed) * 60f;
        float target;
        if(!n.live) target = 0f;
        else if(flow < 0.5f) target = 0.12f;
        else target = Mathf.clamp(Mathf.log(10f, 1f + flow) / 3f, 0.2f, 1f);
        n.act = dt > 0f ? Mathf.lerp(n.act, target, 1f - (float)Math.pow(0.97, dt)) : n.act;
        n.deficit = n.live && needed > 0.0001f ? Mathf.clamp(1f - g.getSatisfaction()) : 0f;
        if(n.deficit < 0.04f) n.deficit = 0f;

        float speed = (0.35f + n.act) * dt;
        n.dist += speed;

        if(frame - n.centers > 45){
            n.centers = frame;
            centers(g, n);
        }
        return n;
    }

    /** Центры генераторов и потребителей сети (на больших сетях — по выборке): от первого ко второму течёт энергия. */
    static void centers(PowerGraph g, Net n){
        float px = 0f, py = 0f, cx = 0f, cy = 0f;
        int pc = 0, cc = 0;
        var src = g.producers.size > 0 ? g.producers : g.batteries;
        int step = Math.max(1, src.size / 48);
        for(int i = 0; i < src.size; i += step){
            Building p = src.items[i];
            if(p == null) continue;
            px += p.x;
            py += p.y;
            pc++;
        }
        step = Math.max(1, g.consumers.size / 48);
        for(int i = 0; i < g.consumers.size; i += step){
            Building c = g.consumers.items[i];
            if(c == null) continue;
            cx += c.x;
            cy += c.y;
            cc++;
        }
        n.hasDir = false;
        if(pc == 0 || cc == 0) return;
        float dx = cx / cc - px / pc, dy = cy / cc - py / pc;
        float len = Mathf.len(dx, dy);
        if(len < 24f) return;
        n.ux = dx / len;
        n.uy = dy / len;
        n.hasDir = true;
    }

    /**
     * Роль концевого блока: 1 — отдаёт энергию, −1 — берёт, 0 — сейчас не течёт.
     * Узлы — не роль (кроме бесконечного источника энергии, он — PowerNode).
     */
    static int role(Building b, Net n){
        var block = b.block;
        if(block instanceof PowerNode || block instanceof BeamNode){
            return block.outputsPower && !block.consumesPower ? 1 : 0;
        }
        if(block.consPower != null && block.consPower.buffered && block.outputsPower){
            //аккумулятор: пока в сети избыток — заряжается (берёт), иначе отдаёт
            if(n.balance > 0.0001f) return -1;
            return b.power != null && b.power.status > 0.01f ? 1 : 0;
        }
        if(block.outputsPower && !block.consumesPower){
            float eff = b instanceof PowerGenerator.GeneratorBuild g ? g.productionEfficiency : 1f;
            return eff > 0.01f ? 1 : 0;
        }
        if(block.consumesPower){
            return b.enabled && b.shouldConsume() ? -1 : 0;
        }
        return 0;
    }

    // ───────────────────────────── узлы ─────────────────────────────

    static void power(PowerNode.PowerNodeBuild b){
        PowerNode node = (PowerNode)b.block;
        Net n = net(b.power.graph);
        if(!n.live) return;
        //у узла с множеством связей свечения на концах складываются в одно пятно — гасим по их числу
        float crowd = 1f / Mathf.sqrt(Math.max(1, b.power.links.size));
        for(int i = 0; i < b.power.links.size; i++){
            Building link = Vars.world.build(b.power.links.get(i));
            if(!node.linkValid(b, link)) continue;
            if(link.block instanceof PowerNode && link.id >= b.id) continue;

            float ang = Angles.angle(b.x, b.y, link.x, link.y);
            float vx = Mathf.cosDeg(ang), vy = Mathf.sinDeg(ang);
            float len1 = b.block.size * Vars.tilesize / 2f - 1.5f, len2 = link.block.size * Vars.tilesize / 2f - 1.5f;
            float wd = 12f * node.laserScale;
            run(b, link, node.laser, b.x + vx * len1, b.y + vy * len1, link.x - vx * len2, link.y - vy * len2, wd, n, serpulo, crowd);
            if(sprites >= maxSprites) return;
        }
    }

    static void beam(BeamNode.BeamNodeBuild b){
        BeamNode node = (BeamNode)b.block;
        Net n = null;
        for(int i = 0; i < 4; i++){
            Tile dest = b.dests[i];
            Building other = b.links[i];
            if(dest == null || other == null || !other.wasVisible) continue;
            if(other.block instanceof BeamNode on && !((other.tileX() != b.tileX() && other.tileY() != b.tileY())
                || (other.id > b.id && node.range >= on.range) || node.range > on.range)) continue;

            int dst = Math.max(Math.abs(dest.x - b.tile.x), Math.abs(dest.y - b.tile.y));
            if(dst <= 1 + b.block.size / 2) continue;

            if(n == null){
                n = net(b.power.graph);
                if(!n.live) return;
            }
            var point = arc.math.geom.Geometry.d4[i];
            float poff = Vars.tilesize / 2f;
            run(b, other, node.laser, b.x + poff * b.block.size * point.x, b.y + poff * b.block.size * point.y,
                dest.worldx() - poff * point.x, dest.worldy() - poff * point.y, 12f * node.laserWidth, n, erekir, 0.8f);
            if(sprites >= maxSprites) return;
        }
    }

    // ───────────────────────────── линия ─────────────────────────────

    /** Одна связь: a — узел, который её рисует, other — второй конец; (sx,sy)–(ex,ey) — видимая часть лазера, line — его текстура. */
    static void run(Building a, Building other, TextureRegion line, float sx, float sy, float ex, float ey, float wd, Net n, Style st, float crowd){
        float dx = ex - sx, dy = ey - sy;
        float L = Mathf.len(dx, dy);
        if(L < 6f) return;
        //целиком вне кадра — не рисуем
        if(!view.overlaps(Math.min(sx, ex), Math.min(sy, ey), Math.abs(dx), Math.abs(dy))) return;

        //сила связи: узел–узел всегда, остальным — только пока блок реально отдаёт или берёт энергию
        float k = n.act;
        boolean otherNode = other.block instanceof PowerNode || other.block instanceof BeamNode;
        int ro = role(other, n);
        if(!(otherNode && ro == 0)){
            if(ro == 0) return;
            if(ro > 0 && other instanceof PowerGenerator.GeneratorBuild g) k *= Mathf.clamp(0.3f + g.productionEfficiency);
        }
        if(k < 0.04f) return;
        runs++;

        float lodK = lod * Renderer.laserOpacity;
        float ux = dx / L, uy = dy / L;
        float ang = Mathf.angle(dx, dy);
        float lineWd = Math.max(wd, 2f);
        float br = Math.min(amount, 1.2f) * denseK;

        //цвет: к тёплому от нагрузки, при нехватке — краснеет
        float d = n.deficit;
        float tint = Math.min(1f, d * 1.8f);
        float cr = Mathf.lerp(st.gr, st.lr, tint), cg = Mathf.lerp(st.gg, st.lg, tint), cb = Mathf.lerp(st.gb, st.lb, tint);

        //дыхание: вся сеть в такт, фаза чуть сдвинута вдоль течения — гребень медленно ползёт от источников к потребителям
        float cyc = (float)((n.dist * st.speedMul / 80.0) % 1000.0);
        float along = n.hasDir ? ((sx + dx * 0.5f) * n.ux + (sy + dy * 0.5f) * n.uy) / 700f : 0f;
        float w = 0.5f - 0.5f * Mathf.cos((cyc - along) * Mathf.PI2);
        w = w * w * (3f - 2f * w);
        float amp = (0.35f + 0.65f * k) * lodK * br;
        if(d > 0f){
            //нехватка: дыхание рвётся — связь то гаснет, то вспыхивает
            float f = hash(a.id * 131 + other.id * 17 + (int)(frame / 2));
            amp *= f < d * 0.7f ? 0.15f : 0.65f + 0.35f * f;
        }
        if(amp < 0.01f) return;

        //свечение вдоль линии: несколько перекрытых мягких пятен, чтобы длинный лазер горел ровно, а не только посередине
        float th = (lineWd * 2.3f + 5f) * st.widMul * (0.85f + 0.3f * w);
        int seg = Mathf.clamp((int)Math.ceil(L / 40f), 1, 6);
        float segL = L / seg;
        Draw.color(cr, cg, cb, (0.07f + 0.22f * w) * amp);
        for(int i = 0; i < seg; i++){
            float t = (i + 0.5f) / seg;
            Draw.rect(soft, sx + dx * t, sy + dy * t, segL * 1.9f + th, th, ang);
        }
        sprites += seg;

        //свечение на концах — в такт дыханию
        float rad = (lineWd * 1.4f + 3.5f) * st.halo * (0.85f + 0.3f * w);
        Draw.color(cr, cg, cb, (0.08f + 0.2f * w) * amp * crowd);
        Draw.rect(soft, sx, sy, rad * 1.6f, rad * 1.6f);
        Draw.rect(soft, ex, ey, rad * 1.6f, rad * 1.6f);
        sprites += 2;

        //сердцевина: текстура самого лазера поверх, вспыхивает на гребне. Атласная — выше мягких, чтобы не дробить вызовы отрисовки
        float tr = lineWd * 0.667f;
        if(line != null && L > tr * 2f + 2f){
            Draw.z(z + Grit.over);
            Draw.color(cr, cg, cb, (0.06f + 0.34f * w) * amp);
            Lines.stroke(lineWd * (0.9f + 0.35f * w));
            Lines.line(line, sx + ux * tr, sy + uy * tr, ex - ux * tr, ey - uy * tr, false);
            Lines.stroke(1f);
            Draw.z(z);
            sprites++;
        }

        //искры на линии при нехватке энергии
        if(d > 0.05f && dt > 0f && ppu >= 0.8f && sparks < 4 && amount > 0f){
            if(Mathf.random() < d * 0.02f * amount * dt){
                sparks++;
                float t = Mathf.random();
                float spd = 0.6f + Mathf.random() * 1.2f;
                Grit.spark(sx + dx * t, sy + dy * t, Mathf.random(360f), spd, 14f + Mathf.random(14f), 4.5f, 1f, 0.7f, 0.3f);
            }
        }
    }

    /** Дешёвый хэш в [0, 1). */
    static float hash(int x){
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        x *= 0x846ca68b;
        x ^= x >>> 16;
        return (x >>> 8) / 16777216f;
    }
}
