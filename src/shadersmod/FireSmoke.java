package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.struct.IntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.ctype.UnlockableContent;
import mindustry.game.EventType.BlockDestroyEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Building;
import mindustry.gen.Fire;
import mindustry.gen.Groups;
import mindustry.gen.Puddle;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.meta.Env;

import java.lang.reflect.Field;

/**
 * Дым пожаров: чем горит — такой и дым, чем больше горючего — тем он гуще, шире и выше.
 *
 * Ваниль рисует у огня только язычок пламени. Здесь для каждого очага (постройка целиком или клетка земли 4×4) считаем,
 * что в нём горит: предметы и жидкости постройки (у турелей — ещё и патроны), лужа под огнём, смоляной пол. Вес вещества —
 * его горючесть × количество. Сумма весов задаёт силу дыма, доли — какого цвета очередной клуб: склад с углём и спорами
 * пускает вперемешку чёрные и фиолетовые. Горящая постройка без горючего едва дымит серым.
 *
 * Клубы живут в «высотном» слое Sky (перспектива, верховой ветерок, ветер погоды), но в своём кольце: в общем долгий пожар
 * за несколько секунд прокручивал бы его и стирал шлейфы капсул. Взорвавшийся склад горючего ещё несколько секунд дымит на месте.
 * Только картинка: на игру не влияет.
 */
final class FireSmoke{
    static final float scanEvery = 8f;
    /** Столько «горючего веса» даёт самый густой дым (полный контейнер угля или спор — почти столько). */
    static final float fullAt = 420f;
    /** Потолок клубов за тик на все пожары разом. */
    static final float maxRate = 4f;
    static final int maxWrecks = 40;

    //что ещё сыплется из огня, кроме дыма
    static final int NONE = 0, EMBERS = 1, GLOW = 2, SPARKS = 3, POPS = 4, MOTES = 5, FLICKER = 6;

    static final class Fuel{
        final float r, g, b, alpha, size, rise, life, spread;
        final int fx;

        Fuel(float r, float g, float b, float alpha, float size, float rise, float life, float spread, int fx){
            this.r = r;
            this.g = g;
            this.b = b;
            this.alpha = alpha;
            this.size = size;
            this.rise = rise;
            this.life = life;
            this.spread = spread;
            this.fx = fx;
        }
    }

    //                                   цвет (освещённый бок)  альфа размер подъём жизнь расползание
    static final Fuel
        generic  = new Fuel(0.58f, 0.57f, 0.55f, 0.55f, 0.8f, 1f, 0.8f, 0f, NONE),
        coal     = new Fuel(0.19f, 0.18f, 0.18f, 1.2f, 1.15f, 1f, 1.05f, 0f, EMBERS),
        oil      = new Fuel(0.18f, 0.17f, 0.19f, 1.15f, 1.3f, 0.85f, 1.25f, 0f, GLOW),
        pyratite = new Fuel(0.56f, 0.38f, 0.14f, 0.95f, 0.95f, 1.35f, 0.9f, 0f, SPARKS),
        blast    = new Fuel(0.48f, 0.19f, 0.14f, 1f, 1f, 1.2f, 0.9f, 0f, POPS),
        spore    = new Fuel(0.45f, 0.28f, 0.68f, 0.95f, 1.15f, 0.75f, 1.2f, 0f, MOTES),
        plastic  = new Fuel(0.29f, 0.33f, 0.15f, 1f, 0.9f, 0.9f, 1.1f, 0f, NONE),
        arkycite = new Fuel(0.30f, 0.45f, 0.18f, 0.9f, 1.1f, 0.7f, 1.1f, 0f, NONE),
        hydrogen = new Fuel(0.80f, 0.86f, 1f, 0.45f, 0.8f, 1.7f, 0.55f, 0f, FLICKER),
        ozone    = new Fuel(0.95f, 0.64f, 0.88f, 0.5f, 0.9f, 1.4f, 0.65f, 0f, NONE),
        //дициан тяжелее воздуха: не столбом, а стелется (подъём почти нулевой — и наклона нет)
        cyanogen = new Fuel(0.42f, 0.80f, 0.60f, 0.65f, 1.25f, 0.12f, 1.2f, 0.45f, NONE);

    static final ObjectMap<UnlockableContent, Fuel> fuels = new ObjectMap<>();

    /** Очаг: постройка целиком, клетка земли 4×4 или обломки взорвавшегося склада. */
    static final class Src{
        float x, y, half, sumX, sumY, total, intensity, age, lifetime;
        int fires, n;
        boolean building;
        final Fuel[] fuel = new Fuel[8];
        final float[] weight = new float[8];

        Src reset(){
            x = y = half = sumX = sumY = total = intensity = age = lifetime = 0f;
            fires = n = 0;
            building = false;
            return this;
        }

        void add(Fuel f, float w){
            if(w <= 0f) return;
            total += w;
            for(int i = 0; i < n; i++){
                if(fuel[i] == f){
                    weight[i] += w;
                    return;
                }
            }
            if(n == fuel.length){
                weight[n - 1] += w;
                return;
            }
            fuel[n] = f;
            weight[n] = w;
            n++;
        }

        /** Вещество очередного клуба — по долям. */
        Fuel pick(){
            if(n == 0) return generic;
            float r = rand.random(total);
            for(int i = 0; i < n; i++){
                r -= weight[i];
                if(r <= 0f) return fuel[i];
            }
            return fuel[n - 1];
        }
    }

    static final Seq<Src> srcs = new Seq<>(), free = new Seq<>(), wrecks = new Seq<>();
    static final IntMap<Src> byKey = new IntMap<>();
    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final TextureRegion[] texs = new TextureRegion[4];
    static Field hidingBlocks;
    static float scanTimer, amount, warm;
    /** Во сколько раз крупнее клубы, когда пожаров больше, чем влезает в потолок: реже, зато тучей, а не точками. */
    static float grow = 1f;
    /** Для стенда: очагов в кадре и самый сильный. */
    static int seen;
    static float strongest;

    private FireSmoke(){}

    static void init(){
        fuels.put(Items.coal, coal);
        fuels.put(Items.pyratite, pyratite);
        fuels.put(Items.blastCompound, blast);
        fuels.put(Items.sporePod, spore);
        fuels.put(Items.plastanium, plastic);
        fuels.put(Liquids.oil, oil);
        fuels.put(Liquids.arkycite, arkycite);
        fuels.put(Liquids.hydrogen, hydrogen);
        fuels.put(Liquids.ozone, ozone);
        fuels.put(Liquids.cyanogen, cyanogen);
        try{
            //в клиенте-форке огонь прячется вместе с постройками — дым без огня не нужен
            hidingBlocks = Class.forName("mindustry.client.ClientVars", true, Vars.class.getClassLoader()).getField("hidingBlocks");
        }catch(Throwable ignored){
            hidingBlocks = null;
        }
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.on(BlockDestroyEvent.class, e -> {
            try{
                wreck(e.tile);
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] fire smoke", t);
            }
        });
        Events.run(Trigger.draw, () -> {
            try{
                update();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] fire smoke", t);
                clear();
            }
        });
    }

    static void clear(){
        free.addAll(srcs);
        free.addAll(wrecks);
        srcs.clear();
        wrecks.clear();
        byKey.clear();
        scanTimer = 0f;
    }

    static Src obtain(){
        return free.isEmpty() ? new Src() : free.pop().reset();
    }

    /** Вещество предмета или жидкости; модовые горючие — своим цветом, притемнённым. */
    static Fuel fuel(UnlockableContent c, Color color){
        Fuel f = fuels.get(c);
        if(f == null){
            f = new Fuel(color.r * 0.45f + 0.04f, color.g * 0.45f + 0.04f, color.b * 0.45f + 0.04f, 1f, 1f, 1f, 1f, 0f, NONE);
            fuels.put(c, f);
        }
        return f;
    }

    static void addItem(Src s, Item item, float count){
        if(item.flammability > 0f && count > 0f) s.add(fuel(item, item.color), item.flammability * count);
    }

    static void addLiquid(Src s, Liquid liquid, float count){
        //жидкости считают не штуками: 1 ед. весит чуть меньше предмета
        if(liquid.flammability > 0f && count > 0.5f) s.add(fuel(liquid, liquid.color), liquid.flammability * count * 0.7f);
    }

    static void contents(Src s, Building b){
        if(b.items != null) b.items.each((item, count) -> addItem(s, item, count));
        if(b.liquids != null) b.liquids.each((liquid, count) -> addLiquid(s, liquid, count));
        //патроны турелей лежат не в items
        if(b instanceof ItemTurret.ItemTurretBuild t){
            ItemTurret block = (ItemTurret)t.block;
            for(int i = 0; i < t.ammo.size; i++){
                if(t.ammo.get(i) instanceof ItemTurret.ItemEntry e){
                    mindustry.entities.bullet.BulletType type = block.ammoTypes.get(e.item);
                    addItem(s, e.item, e.amount / Math.max(type == null ? 1f : type.ammoMultiplier, 1f));
                }
            }
        }
    }

    static float intensity(float total){
        return Math.min(1f, Mathf.sqrt(total / fullAt));
    }

    static boolean hidden(Tile tile){
        return Vars.state.rules.fog && Vars.player != null && !Vars.fogControl.isVisibleTile(Vars.player.team(), tile.x, tile.y);
    }

    static void scan(){
        free.addAll(srcs);
        srcs.clear();
        byKey.clear();
        //отдельной группы огней в 160.7 нет — они среди всего рисуемого
        Groups.draw.each(d -> {
            if(d instanceof Fire f) addFire(f);
        });
        seen = 0;
        strongest = 0f;
        for(int i = srcs.size - 1; i >= 0; i--){
            Src s = srcs.get(i);
            if(!s.building){
                s.x = s.sumX / s.fires;
                s.y = s.sumY / s.fires;
                s.half = 4f + Math.min(12f, Mathf.sqrt(s.fires) * 3f);
            }
            //горящая постройка без горючего — жиденький серый дым; голая земля не дымит
            s.intensity = s.total > 0f ? intensity(s.total) : s.building ? 0.08f : 0f;
            if(s.intensity <= 0f){
                free.add(srcs.remove(i));
                continue;
            }
            seen++;
            strongest = Math.max(strongest, s.intensity);
        }
    }

    static void addFire(Fire f){
        Tile tile = f.tile;
        if(tile == null || !view.contains(f.x, f.y) || hidden(tile)) return;
        Building b = tile.build;
        int key = b != null ? b.id : -(1 + (tile.x >> 2) + (tile.y >> 2) * 4096);
        Src s = byKey.get(key);
        if(s == null){
            s = obtain();
            byKey.put(key, s);
            srcs.add(s);
            if(b != null){
                s.building = true;
                s.x = b.x;
                s.y = b.y;
                s.half = b.block.size * Vars.tilesize / 2f;
                contents(s, b);
            }
        }
        s.fires++;
        s.sumX += f.x;
        s.sumY += f.y;
        Puddle p = mindustry.entities.Puddles.get(tile);
        if(p != null && p.liquid != null){
            addLiquid(s, p.liquid, p.amount);
        }else if(b == null && tile.block() == mindustry.content.Blocks.air){
            Liquid drop = tile.floor().liquidDrop;
            if(drop != null) addLiquid(s, drop, 25f);
        }
    }

    /** Взорвалась постройка с горючим — обломки ещё дымят (сами огни на голой земле гаснут за пару секунд). */
    static void wreck(Tile tile){
        Building b = tile == null ? null : tile.build;
        if(b == null || Vars.headless || !Vars.state.rules.fire || !Vars.state.rules.hasEnv(Env.oxygen)) return;
        if(Puffs.amount(FxSettings.fireSmoke) <= 0f || hidden(b.tile)) return;
        Src s = obtain();
        contents(s, b);
        if(s.total < 8f){
            free.add(s);
            return;
        }
        s.building = true;
        s.x = b.x;
        s.y = b.y;
        s.half = b.block.size * Vars.tilesize / 2f;
        s.intensity = intensity(s.total);
        s.lifetime = 240f + 360f * s.intensity;
        if(wrecks.size >= maxWrecks) free.add(wrecks.remove(0));
        wrecks.add(s);
    }

    static boolean blocksHidden(){
        try{
            return hidingBlocks != null && hidingBlocks.getBoolean(null);
        }catch(Throwable t){
            return false;
        }
    }

    /** Клубов за тик от очага силы i при ползунке 100%. */
    static float rate(float i){
        return 0.045f + 0.16f * i;
    }

    static void update(){
        amount = Puffs.amount(FxSettings.fireSmoke);
        if(amount <= 0f || Vars.state.isMenu() || blocksHidden()) return;
        float dt = Vars.state.isPaused() ? 0f : Time.delta;
        if(dt <= 0f) return;
        Core.camera.bounds(view);
        view.grow(160f);
        if((scanTimer -= dt) <= 0f){
            scanTimer = scanEvery;
            scan();
        }
        //ночью низ столба подсвечен огнём сильнее
        warm = 0.2f + 0.6f * (Vars.state.rules.lighting ? Mathf.clamp(Vars.state.rules.ambientLight.a) : 0f);

        float sum = 0f;
        for(int i = 0; i < srcs.size; i++) sum += rate(srcs.get(i).intensity) * amount;
        for(int i = wrecks.size - 1; i >= 0; i--){
            Src s = wrecks.get(i);
            s.age += dt;
            if(s.age >= s.lifetime){
                free.add(wrecks.remove(i));
                continue;
            }
            sum += rate(s.intensity) * amount * fade(s);
        }
        //клуб живёт ~4 с: чтобы кольцо не затирало ещё видимые, на маленьком лимите сыплем реже (и крупнее)
        float limit = Math.min(maxRate, Sky.fireRing.length / 500f);
        float scl = sum > limit ? limit / sum : 1f;
        grow = scl < 1f ? Math.min(2.5f, 1f / Mathf.sqrt(scl)) : 1f;
        for(int i = 0; i < srcs.size; i++) emit(srcs.get(i), amount * scl, dt);
        for(int i = 0; i < wrecks.size; i++){
            Src s = wrecks.get(i);
            if(view.contains(s.x, s.y)) emit(s, amount * scl * fade(s), dt);
        }
    }

    static float fade(Src s){
        return Mathf.clamp((1f - s.age / s.lifetime) * 1.6f);
    }

    static void emit(Src s, float scl, float dt){
        if(rand.chance(Math.min(1f, rate(s.intensity) * scl * dt))) puff(s);
        extras(s, scl, dt);
    }

    static void puff(Src s){
        Fuel f = s.pick();
        float i = s.intensity;
        float spread = s.half * 0.55f;
        //крупные клубы большого пожара рождаются сразу над пламенем, иначе оно закрывает весь дым
        Sky.P p = Sky.soot(s.x + rand.range(spread), s.y + rand.range(spread), 3f + 5f * (grow - 1f),
            rand.random(130f, 190f) * (0.8f + 0.5f * i) * f.life,
            ((1.4f + 1.2f * i) * f.size + s.half * 0.08f) * grow,
            (3.5f + 6f * i + s.half * 0.25f) * f.size * rand.random(0.7f, 1.25f) * grow);
        //разная яркость соседних клубов — иначе тёмный столб сливается в одну кляксу
        float k = 1f + rand.range(0.18f);
        p.r = Math.min(1f, f.r * k);
        p.g = Math.min(1f, f.g * k);
        p.b = Math.min(1f, f.b * k);
        p.a = Math.min(0.8f, (0.3f + 0.26f * i) * f.alpha);
        p.warm = warm;
        p.vh = rand.random(0.26f, 0.4f) * (0.7f + 0.7f * i) * f.rise * (1f + 0.25f * (grow - 1f));
        p.dragH = 0.0045f;
        if(f.spread > 0f){
            float ang = rand.random(360f), v = rand.random(0.4f, 1f) * f.spread;
            p.vx = Mathf.cosDeg(ang) * v;
            p.vy = Mathf.sinDeg(ang) * v;
            p.drag = 0.018f;
        }else{
            p.vx = rand.range(0.09f);
            p.vy = rand.range(0.09f);
            p.drag = 0.01f;
        }
    }

    static void extras(Src s, float scl, float dt){
        if(s.n == 0) return;
        Fuel f = s.pick();
        float i = s.intensity, h = s.half;
        switch(f.fx){
            case EMBERS -> {
                if(rand.chance((0.012f + 0.03f * i) * scl * dt)) spark(s, 1f, rand.random(0.45f, 0.6f), 0.15f, 0.35f);
            }
            case SPARKS -> {
                if(rand.chance((0.05f + 0.14f * i) * scl * dt)) spark(s, 1f, rand.random(0.7f, 0.9f), 0.25f, 0.6f);
            }
            case GLOW -> {
                //рыжие языки внутри чёрного низа
                if(rand.chance((0.03f + 0.04f * i) * scl * dt)){
                    Sky.P p = Sky.fireEmber(s.x + rand.range(h * 0.6f), s.y + rand.range(h * 0.6f), 3f, rand.random(18f, 32f),
                        2f + h * 0.15f, 4f + h * 0.25f, 1f, 0.45f, 0.08f, 0.4f);
                    p.vh = rand.random(0.15f, 0.3f);
                }
            }
            case POPS -> {
                if(rand.chance((0.006f + 0.02f * i) * scl * dt)){
                    float x = s.x + rand.range(h * 0.7f), y = s.y + rand.range(h * 0.7f);
                    Sky.fireEmber(x, y, 4f, rand.random(8f, 13f), 3f, rand.random(5f, 8f), 1f, 0.62f, 0.3f, 0.75f);
                    for(int k = 0; k < 3; k++) spark(s, 1f, 0.55f, 0.3f, 0.7f);
                }
            }
            case MOTES -> {
                if(rand.chance((0.03f + 0.09f * i) * scl * dt)){
                    Sky.P p = Sky.fireEmber(s.x + rand.range(h), s.y + rand.range(h), 4f, rand.random(100f, 180f),
                        rand.random(0.9f, 1.5f), 0.8f, 0.78f, 0.55f, 1f, 0.75f);
                    p.vh = rand.random(0.12f, 0.3f);
                    p.vx = rand.range(0.18f);
                    p.vy = rand.range(0.18f);
                    p.drag = 0.008f;
                    p.lean = 1f;
                }
            }
            case FLICKER -> {
                if(rand.chance((0.04f + 0.08f * i) * scl * dt)){
                    Sky.fireEmber(s.x + rand.range(h * 0.7f), s.y + rand.range(h * 0.7f), 4f, rand.random(14f, 28f),
                        rand.random(2f, 4f), 1.5f, 0.45f, 0.62f, 1f, 0.55f);
                }
            }
            default -> {}
        }
    }

    static void spark(Src s, float r, float g, float b, float speed){
        Sky.P p = Sky.fireEmber(s.x + rand.range(s.half * 0.6f), s.y + rand.range(s.half * 0.6f), 4f, rand.random(35f, 70f),
            0.6f, rand.random(1.1f, 1.8f), r, g, b, 0.9f);
        p.vh = rand.random(speed, speed * 2f);
        p.dragH = 0.012f;
        p.lean = 0.7f;
        p.vx = rand.range(speed);
        p.vy = rand.range(speed);
        p.drag = 0.03f;
    }

    /** Клуб: несколько слипшихся комков, светлее со стороны солнца (сверху справа). Мягкий круг на тёмном дыме читался кляксой. */
    static TextureRegion tex(int variant){
        if(texs[0] == null) build();
        return texs[variant];
    }

    /** Все варианты в одной текстуре: иначе при сотнях клубов отрисовка дробится на каждой смене картинки. */
    static void build(){
        int n = 64;
        Pixmap pix = new Pixmap(n * 2, n * 2);
        for(int variant = 0; variant < texs.length; variant++) lumps(pix, variant % 2 * n, variant / 2 * n, n, new Rand(1931 + variant * 77));
        Texture t = new Texture(pix);
        t.setFilter(Texture.TextureFilter.linear);
        pix.dispose();
        for(int variant = 0; variant < texs.length; variant++) texs[variant] = new TextureRegion(t, variant % 2 * n, variant / 2 * n, n, n);
    }

    static void lumps(Pixmap pix, int ox, int oy, int n, Rand r){
        int lumps = 8;
        float[] lx = new float[lumps], ly = new float[lumps], lr = new float[lumps];
        lr[0] = 0.62f;
        for(int i = 1; i < lumps; i++){
            float ang = i * 360f / (lumps - 1) + r.range(22f), dist = r.random(0.36f, 0.52f);
            lx[i] = Mathf.cosDeg(ang) * dist;
            ly[i] = Mathf.sinDeg(ang) * dist;
            //запас до края, чтобы соседняя картинка атласа не подмешивалась
            lr[i] = Math.min(r.random(0.28f, 0.44f), 0.92f - dist);
        }
        for(int y = 0; y < n; y++){
            for(int x = 0; x < n; x++){
                float u = (x + 0.5f) / (n / 2f) - 1f, v = 1f - (y + 0.5f) / (n / 2f);
                float best = 0f, lit = 0f, weights = 0f;
                for(int i = 0; i < lumps; i++){
                    float dx = u - lx[i], dy = v - ly[i];
                    float d = 1f - Mathf.sqrt(dx * dx + dy * dy) / lr[i];
                    if(d <= 0f) continue;
                    best = Math.max(best, d);
                    float w = d * d;
                    lit += w * Mathf.clamp(0.5f + 0.55f * (dx + dy) / lr[i]);
                    weights += w;
                }
                float a = Mathf.clamp(best / 0.45f);
                a = a * a * (3f - 2f * a);
                float side = Mathf.clamp(0.5f + 0.45f * (u + v));
                float br = Math.min(1f, 0.48f + 0.32f * (weights > 0f ? lit / weights : side) + 0.2f * side);
                pix.setRaw(ox + x, oy + y, Color.rgba8888(br, br, br, a));
            }
        }
    }
}
