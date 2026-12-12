package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Geometry;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.Conveyor.ConveyorBuild;
import mindustry.world.blocks.distribution.Duct;
import mindustry.world.blocks.distribution.Duct.DuctBuild;
import mindustry.world.blocks.distribution.StackConveyor.StackConveyorBuild;

/**
 * Свечение «живых» ресурсов:
 *  - радиоактивные (торий, а заодно фазовая ткань и модовые с радиоактивностью ≥ 0.5) — розовое пульсирующее сияние
 *    их собственного цвета + редкие всплывающие искорки над рудой;
 *  - заряженные (кинетический сплав и модовые с зарядом ≥ 0.5) — жёлтое электрическое мерцание + редкие искры.
 * Где светится: руда тория (на полу и в стенах), предметы на конвейерах / трубопроводах-дуктах / пласталевых
 * конвейерах, предмет в руках юнита, высыпанные из построек ресурсы (Props).
 *
 * Ореол — аддитивный, над конвейерами (blockAdditive): подсвечивает и сам предмет, и ленту под ним.
 * Маленькое ядро — в слое свечения PostFx (zGlow) → bloom. Ночью (освещение карты) — ещё и свет.
 */
final class Glow{
    static final int NONE = 0, RADIO = 1, CHARGE = 2;

    /** Ореол над рудой на полу: над лужами (debris−1), под обломками и постройками. */
    static final float zOreFloor = Layer.debris - 0.4f;
    /** Ореол над рудой в стене и над предметами на конвейерах. */
    static final float zOver = Layer.blockAdditive + 0.2f;

    static final Rect view = new Rect();
    static final Rand rand = new Rand();
    static final Color tmp = new Color();

    /** Вид свечения по id предмета (кэш, считается при загрузке мира). */
    static byte[] kinds = new byte[0];
    static float amount, time;

    private Glow(){}

    static void init(){
        Events.on(WorldLoadEvent.class, e -> kinds());
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] glow", t);
                amount = 0f;
            }
        });
    }

    static void kinds(){
        var items = Vars.content.items();
        kinds = new byte[items.size];
        for(Item item : items){
            kinds[item.id] = (byte)(item.radioactivity >= 0.5f ? RADIO : item.charge >= 0.5f ? CHARGE : NONE);
        }
    }

    static boolean glows(Item item){
        if(kinds.length != Vars.content.items().size) kinds();
        return item != null && kinds[item.id] != NONE;
    }

    /**
     * Радиоактивная руда клетки или null. Читается с клетки каждый кадр (только видимые клетки — это дёшево),
     * без кэша на загрузку: руду меняют редактор карт и моды, а кэш бы молча устарел.
     */
    static Item oreItem(Tile t){
        Item drop = t.overlay() == null ? null : t.overlay().itemDrop;
        //стенная руда в v7 — тоже оверлей; на случай модов смотрим и itemDrop самой стены
        if(drop == null && t.block() != null && t.block().itemDrop != null && t.block().isStatic()) drop = t.block().itemDrop;
        return drop != null && kinds[drop.id] == RADIO ? drop : null;
    }

    // ---------- отрисовка ----------

    static void draw(){
        amount = Puffs.amount(FxSettings.glow);
        if(amount <= 0f || Vars.state.isMenu()) return;
        if(kinds.length != Vars.content.items().size) kinds();
        time = Time.time;
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(16f);

        Draw.blend(Blending.additive);
        drawOre();
        Draw.blend();

        for(TeamData data : Vars.state.teams.present){
            if(data.buildingTree != null) data.buildingTree.intersect(view, eachBuild);
        }
        Groups.unit.intersect(view.x, view.y, view.width, view.height, eachUnit);

        Draw.reset();
        Draw.z(z);
    }

    // ---------- руда ----------

    static void drawOre(){
        boolean dt = !Vars.state.isPaused();
        boolean lights = Vars.state.rules.lighting;
        int w = Vars.world.width(), h = Vars.world.height();
        int x0 = Math.max(0, (int)(view.x / Vars.tilesize)), y0 = Math.max(0, (int)(view.y / Vars.tilesize));
        int x1 = Math.min(w - 1, (int)((view.x + view.width) / Vars.tilesize)), y1 = Math.min(h - 1, (int)((view.y + view.height) / Vars.tilesize));
        TextureRegion soft = Puffs.soft();
        //при сильном отдалении клеток в кадре десятки тысяч — ореол оставляем, мелочь (искорки, крупинки) пропускаем
        boolean detail = (x1 - x0) * (y1 - y0) < 9000;

        for(int y = y0; y <= y1; y++){
            for(int x = x0; x <= x1; x++){
                int i = y * w + x;
                Tile t = Vars.world.tiles.geti(i);
                if(t.build != null) continue;
                Item item = oreItem(t);
                if(item == null) continue;
                Color c = item.color;
                boolean wall = t.solid();
                float wx = x * Vars.tilesize, wy = y * Vars.tilesize;
                //у каждой клетки своя фаза и период: руда «дышит» неравномерно, а не мигает всем полем разом
                int hash = Mathf.randomSeed(i, 0, 1 << 20);
                float phase = (hash & 1023) / 1023f * Mathf.PI2;
                float period = 48f + (hash >> 10 & 63);
                float pulse = 0.6f + 0.4f * Mathf.sin(time / period * Mathf.PI2 / 2f + phase);
                float rad = item.radioactivity;
                float k = amount * Mathf.clamp(0.6f + rad * 0.4f, 0.6f, 1.4f);

                Draw.z(wall ? zOver : zOreFloor);
                Draw.color(c.r, c.g, c.b, 0.16f * pulse * k);
                Draw.rect(soft, wx, wy, 20f, 20f);

                if(detail){
                    //2–3 «крупинки» на клетке светятся ярче — как отдельные кристаллы в породе
                    int grains = 2 + (hash >> 16 & 1);
                    for(int g = 0; g < grains; g++){
                        float gx = wx + ((hash >> (g * 3) & 7) - 3.5f) * 0.8f, gy = wy + ((hash >> (g * 3 + 9) & 7) - 3.5f) * 0.8f;
                        float gp = 0.5f + 0.5f * Mathf.sin(time / (period * 0.6f) + phase + g * 2.1f);
                        Draw.color(Mathf.lerp(c.r, 1f, 0.4f), Mathf.lerp(c.g, 1f, 0.4f), Mathf.lerp(c.b, 1f, 0.4f), 0.45f * gp * k);
                        Draw.rect(soft, gx, gy, 3.2f, 3.2f);
                    }

                    //радиоактивные искорки: медленно всплывают и гаснут
                    if(dt && rand.chance(0.0012f * k * rad * Time.delta)){
                        Puffs.Puff p = Puffs.obtain(Puffs.EMBER, wx + rand.range(3f), wy + rand.range(3f), rand.random(60f, 110f), Puffs.zGlow);
                        p.vx = rand.range(0.05f);
                        p.vy = rand.random(0.08f, 0.2f);
                        p.drag = 0.004f;
                        p.r0 = 0.6f;
                        p.r1 = 1.4f;
                        Puffs.color(p, c.r, c.g * 0.9f, c.b, 0.8f);
                    }
                }

                //ночью руда подсвечивает округу; не на каждой клетке — иначе рудное поле сливается в одно пятно
                if(lights && (hash & 3) == 0){
                    Drawf.light(wx, wy, 22f, c, 0.45f * pulse * Math.min(1f, amount));
                }
            }
        }
    }

    // ---------- предметы на конвейерах ----------

    static final Cons<Building> eachBuild = Glow::build;
    static final Cons<Unit> eachUnit = Glow::unit;

    static void build(Building b){
        if(b.items == null) return;
        if(b instanceof ConveyorBuild cb){
            if(cb.len <= 0) return;
            float rot = cb.rotation * 90f;
            float v1x = Angles.trnsx(rot, Vars.tilesize), v1y = Angles.trnsy(rot, Vars.tilesize);
            int lit = 0;
            Item first = null;
            //на забитой ленте до 4 предметов на клетку: ореолы складываются в сплошную «неоновую трубку», в которой
            //не видно самих предметов — ослабляем каждый по плотности
            int n = 0;
            for(int i = 0; i < cb.len && i < cb.ids.length; i++){
                if(cb.ids[i] != null && kinds[cb.ids[i].id] != NONE) n++;
            }
            if(n == 0) return;
            float dens = Math.min(1f, 1.15f / Mathf.sqrt(n));
            for(int i = 0; i < cb.len && i < cb.ids.length; i++){
                Item item = cb.ids[i];
                if(item == null || kinds[item.id] == NONE) continue;
                //позиция — как в ConveyorBuild.draw: вдоль ленты ys, поперёк xs
                float v2x = Angles.trnsx(rot, -Vars.tilesize / 2f, cb.xs[i] * Vars.tilesize / 2f);
                float v2y = Angles.trnsy(rot, -Vars.tilesize / 2f, cb.xs[i] * Vars.tilesize / 2f);
                float ix = cb.x + v1x * cb.ys[i] + v2x, iy = cb.y + v1y * cb.ys[i] + v2y;
                item(item, ix, iy, Vars.itemSize, dens, b.id * 7 + i);
                if(first == null) first = item;
                lit++;
            }
            if(lit > 0) light(b, first, lit);
        }else if(b instanceof DuctBuild db){
            Item item = db.current;
            if(item == null || kinds[item.id] == NONE) return;
            //позиция — как в DuctBuild.draw: от входа (recDir) к выходу (rotation)
            float speed = ((Duct)db.block).speed;
            float progress = Mathf.clamp((db.progress + 1f) / (2f - 1f / speed));
            float fx = Geometry.d4x(db.recDir) * Vars.tilesize / 2f, fy = Geometry.d4y(db.recDir) * Vars.tilesize / 2f;
            float tx = Geometry.d4x(db.rotation) * Vars.tilesize / 2f, ty = Geometry.d4y(db.rotation) * Vars.tilesize / 2f;
            item(item, db.x + Mathf.lerp(fx, tx, progress), db.y + Mathf.lerp(fy, ty, progress), Vars.itemSize, 1f, b.id);
            light(b, item, 1);
        }else if(b instanceof StackConveyorBuild sb){
            Item item = sb.lastItem;
            if(item == null || kinds[item.id] == NONE || sb.items.total() <= 0) return;
            //стопка едет от предыдущего звена (link) к этому
            Tile from = Vars.world.tile(sb.link);
            float t = 1f - Mathf.clamp(sb.cooldown);
            float ix = from == null ? sb.x : Mathf.lerp(from.worldx(), sb.x, t);
            float iy = from == null ? sb.y : Mathf.lerp(from.worldy(), sb.y, t);
            item(item, ix, iy, Vars.itemSize * 1.6f, 1f, b.id);
            light(b, item, 3);
        }
    }

    /** Ночью — один источник света на постройку (а не на каждый предмет): свет дорогой, а на ленте их по 3–4. */
    static void light(Building b, Item item, int count){
        if(!Vars.state.rules.lighting) return;
        Drawf.light(b.x, b.y, 10f + count * 3f, item.color, 0.35f * Math.min(1f, amount));
    }

    static void unit(Unit u){
        if(u.dead || u.type == null || u.itemTime <= 0.01f) return;
        Item item = u.item();
        if(item == null || kinds[item.id] == NONE || u.stack.amount <= 0) return;
        if(u.inFogTo(Vars.player.team())) return;
        float ix = u.x + Angles.trnsx(u.rotation + 180f, u.type.itemOffsetY), iy = u.y + Angles.trnsy(u.rotation + 180f, u.type.itemOffsetY);
        item(item, ix, iy, Vars.itemSize * u.itemTime, u.itemTime, u.id);
        if(Vars.state.rules.lighting) Drawf.light(ix, iy, 14f, item.color, 0.4f * Math.min(1f, amount));
    }

    /** Свечение одного предмета размером size в точке (x, y). Смешение возвращает в обычное; слой (Draw.z) — нет. */
    static void item(Item item, float x, float y, float size, float alpha, int seed){
        if(amount <= 0f) return;
        if(kinds.length != Vars.content.items().size) kinds();
        int kind = kinds[item.id];
        if(kind == NONE) return;
        Draw.blend(Blending.additive);
        TextureRegion soft = Puffs.soft();
        Color c = item.color;
        float k = alpha * Math.min(1.5f, amount);

        float pulse;
        if(kind == RADIO){
            //ровное «дыхание», у каждого предмета своя фаза
            pulse = 0.65f + 0.35f * Mathf.sin(time / 22f + seed * 1.37f);
        }else{
            //электричество: ступенчатое случайное мерцание (меняется каждые 3 тика) + быстрая рябь
            int step = (int)(time / 3f);
            pulse = 0.45f + 0.4f * Mathf.randomSeed(step * 31L + seed) + 0.15f * Mathf.absin(time + seed, 1.3f, 1f);
        }

        Draw.z(zOver);
        Draw.color(c.r, c.g, c.b, 0.2f * pulse * k);
        Draw.rect(soft, x, y, size * 3.4f, size * 3.4f);

        //ядро — в захвате свечения PostFx: получает bloom
        Draw.z(Puffs.zGlow);
        Draw.color(Mathf.lerp(c.r, 1f, 0.35f), Mathf.lerp(c.g, 1f, 0.35f), Mathf.lerp(c.b, 1f, 0.35f), 0.38f * pulse * k);
        Draw.rect(soft, x, y, size * 1.5f, size * 1.5f);

        if(kind == CHARGE && !Vars.state.isPaused() && rand.chance(0.0035f * amount * Time.delta)){
            //редкий разряд: пара искр цвета сплава
            int n = rand.random(1, 2);
            for(int i = 0; i < n; i++){
                Puffs.Puff p = Puffs.spark(x, y, rand.random(360f), rand.random(0.6f, 1.3f), rand.random(6f, 11f));
                Puffs.color(p, 1f, Mathf.lerp(c.g, 1f, 0.3f), Mathf.lerp(c.b, 1f, 0.5f), 1f);
                p.r0 = rand.random(1.2f, 2.2f);
            }
        }
        Draw.blend();
    }
}
