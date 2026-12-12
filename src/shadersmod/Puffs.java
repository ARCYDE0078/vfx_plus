package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Items;
import mindustry.game.EventType.BlockBuildEndEvent;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;
import mindustry.type.unit.MissileUnitType;
import mindustry.world.Block;
import mindustry.world.blocks.environment.Floor;

/**
 * Лёгкие частицы без «тела»: пыль, дым, искры, капли, круги на жидкости.
 * В отличие от Shards/Props это не куски спрайта, а мягкие пятна и штрихи — каждая живёт секунду-две.
 *
 * Источники:
 *  - окончание стройки блока (BlockBuildEndEvent): по краям блока — брызги на жидкости, пыль на песке/снегу/земле,
 *    искры на металлических плитах, мелкая крошка на камне (камешки — физические, их ведёт Props);
 *  - сильно повреждённые юниты (меньше половины здоровья): дым, ниже четверти — ещё тлеющие угольки и искры;
 *  - всплески, когда осколок/ресурс/гильза падает в жидкость (splash вызывают Shards и Props).
 *
 * Кольцевой буфер фиксированного размера: при массовой стройке/бое старые частицы затираются, нагрузка не растёт.
 * Не «сливаем» дым в общее облако (так просили): каждая затяжка — отдельное мягкое пятно.
 */
final class Puffs{
    static final int cap = 1600;
    static final Puff[] ring = new Puff[cap];
    static int head, alive;

    static final int DUST = 0, SMOKE = 1, SPARK = 2, DROP = 3, RING = 4, EMBER = 5;

    /** Пыль от стройки: над блоками (35), под юнитами. */
    static final float zDust = Layer.blockOver + 0.5f;
    /** Капли брызг: над блоками, под наземными юнитами. */
    static final float zDrop = Layer.blockOver + 0.6f;
    /** Круги на воде: на полу, над отражениями (floor+0.5) и обломками, под постройками. */
    static final float zRing = Layer.debris + 1.8f;
    /** Дым наземного юнита: над пулями/эффектами, но ВНЕ захвата свечения (bullet-0.03 … effect+0.03) — дым не должен светиться. */
    static final float zSmokeGround = Layer.effect + 0.5f;
    /** Дым летающего юнита: над самой авиацией. Окно ±1 от щитов (125) и лучей стройки (122) не трогаем. */
    static final float zSmokeAir = Layer.flyingUnit + 0.5f;
    /** Искры и угольки: внутри захвата свечения PostFx → получают bloom и отражаются в жидкости. */
    static final float zGlow = Layer.bullet + 0.45f;

    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color tmp = new Color();
    static TextureRegion soft;

    /** Кэш «тип поверхности» по id пола: 0 = ещё не считали. */
    static byte[] floorKinds = new byte[0];
    static final byte FL_LIQUID = 1, FL_DUSTY = 2, FL_STONE = 3, FL_METAL = 4;

    static final class Puff{
        boolean active;
        int kind;
        float x, y, z, vx, vy, vz, drag;
        float r0, r1, life, lifetime, rot;
        float r, g, b, a;
        float layer;
    }

    private Puffs(){}

    static void init(){
        for(int i = 0; i < cap; i++) ring[i] = new Puff();

        Events.on(BlockBuildEndEvent.class, e -> {
            try{
                if(!e.breaking) onBuild(e.tile.build);
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] place fx", t);
            }
        });
        Events.on(WorldLoadEvent.class, e -> clear());
        Events.on(ResetEvent.class, e -> clear());
        Events.run(Trigger.draw, Puffs::draw);
    }

    static void clear(){
        for(Puff p : ring) p.active = false;
        alive = 0;
    }

    /**
     * Своя мягкая круглая текстура (белая, альфа (1−d²)²). Атласный circle-shadow для дыма не годится: у него
     * широкое прозрачное поле и слабый центр, облачко выходит меньше и бледнее заданного радиуса.
     * Создаётся лениво в отрисовке (там точно есть GL-контекст).
     */
    static TextureRegion soft(){
        if(soft == null){
            int n = 64;
            Pixmap pix = new Pixmap(n, n);
            float c = (n - 1) / 2f;
            for(int y = 0; y < n; y++){
                for(int x = 0; x < n; x++){
                    float d = Mathf.len(x - c, y - c) / (n / 2f);
                    float a = d >= 1f ? 0f : (1f - d * d);
                    pix.set(x, y, Color.rgba8888(1f, 1f, 1f, a * a));
                }
            }
            Texture tex = new Texture(pix);
            tex.setFilter(Texture.TextureFilter.linear);
            pix.dispose();
            soft = new TextureRegion(tex);
        }
        return soft;
    }

    static float amount(String key){
        if(!FxSettings.on()) return 0f;
        return FxSettings.get(key) / 100f;
    }

    static Puff obtain(int kind, float x, float y, float lifetime, float layer){
        Puff p = ring[head];
        head = (head + 1) % cap;
        if(!p.active) alive++;
        p.active = true;
        p.kind = kind;
        p.x = x;
        p.y = y;
        p.z = 0f;
        p.vx = p.vy = p.vz = 0f;
        p.drag = 0.04f;
        p.life = 0f;
        p.lifetime = lifetime;
        p.layer = layer;
        p.rot = rand.random(360f);
        p.r0 = 1f;
        p.r1 = 1f;
        return p;
    }

    static void color(Puff p, float r, float g, float b, float a){
        p.r = r;
        p.g = g;
        p.b = b;
        p.a = a;
    }

    // ---------- источники ----------

    /** Тип поверхности пола (для частиц стройки). Модовые полы классифицируются по имени. */
    static byte floorKind(Floor f){
        if(f == null) return FL_STONE;
        if(f.id >= floorKinds.length){
            byte[] next = new byte[Math.max(f.id + 1, floorKinds.length * 2)];
            System.arraycopy(floorKinds, 0, next, 0, floorKinds.length);
            floorKinds = next;
        }
        byte k = floorKinds[f.id];
        if(k != 0) return k;

        String n = f.name;
        if(f.isLiquid){
            k = FL_LIQUID;
        }else if(n.contains("metal") || n.contains("plat") || n.contains("panel") || n.contains("tiles") || n.contains("grate")){
            k = FL_METAL;
        }else if(f.itemDrop == Items.sand || n.contains("sand") || n.contains("dirt") || n.contains("mud") || n.contains("snow") || n.contains("ash")
            || n.contains("salt") || n.contains("grass") || n.contains("moss") || n.contains("soil") || n.contains("dust") || n.contains("char")
            || n.contains("spore") || n.contains("dune") || n.contains("arkyic")){
            k = FL_DUSTY;
        }else{
            k = FL_STONE;
        }
        floorKinds[f.id] = k;
        return k;
    }

    /** Цвет жидкости пола (капли, круги): цвет самой жидкости, иначе средний цвет спрайта пола. */
    static Color liquidColor(Floor f, Color out){
        if(f.liquidDrop != null) out.set(f.liquidDrop.color);
        else out.set(f.mapColor);
        return out;
    }

    /**
     * Цвет пола для частиц стройки: средний цвет его спрайта (mapColor из block_colors — тот же, что на миникарте).
     * У пола из контент-ассета карты без поля mapColor он чёрный — тогда нейтральный серый.
     */
    static Color floorColor(Floor f, Color out){
        if(f == null) return out.set(0.5f, 0.5f, 0.5f, 1f);
        out.set(f.mapColor);
        if(out.r + out.g + out.b < 0.03f) out.set(0.5f, 0.5f, 0.5f, 1f);
        out.a = 1f;
        return out;
    }

    static void onBuild(Building build){
        float a = amount(FxSettings.placeFx);
        if(a <= 0f || build == null || Vars.state.isMenu()) return;
        if(build.inFogTo(Vars.player.team())) return;
        if(!Shards.visible(build.x, build.y, 40f)) return;

        Block block = build.block;
        int size = block.size;
        float half = size * Vars.tilesize / 2f;
        //на каждую клетку периметра — свой пол (блок может стоять на стыке песка и воды)
        int perSide = size;
        float per = Mathf.clamp(a, 0f, 2f);
        boolean ringDone = false;

        for(int side = 0; side < 4; side++){
            //нормаль стороны наружу
            float nx = side == 0 ? 1f : side == 2 ? -1f : 0f;
            float ny = side == 1 ? 1f : side == 3 ? -1f : 0f;
            for(int i = 0; i < perSide; i++){
                float t = ((i + 0.5f) / perSide - 0.5f) * 2f * half;
                //точка на краю и точка чуть внутри (под блоком) — по ней берём пол
                float ex = build.x + nx * half + (nx == 0f ? t : 0f);
                float ey = build.y + ny * half + (ny == 0f ? t : 0f);
                Floor f = Vars.world.floorWorld(ex - nx * 3f, ey - ny * 3f);
                byte kind = floorKind(f);

                int n = Math.max(1, Math.round(rand.random(1f, 2.2f) * per));
                for(int k = 0; k < n; k++){
                    float px = ex + (nx == 0f ? rand.range(3.5f) : nx * rand.random(0.5f));
                    float py = ey + (ny == 0f ? rand.range(3.5f) : ny * rand.random(0.5f));
                    //наружу от стороны с разбросом
                    float ang = Mathf.angle(nx, ny) + rand.range(55f);
                    //все частицы стройки — цвета пола под этой клеткой периметра (вид частиц — по типу пола)
                    floorColor(f, tmp);
                    switch(kind){
                        case FL_LIQUID -> {
                            drop(px, py, ang, rand.random(0.4f, 0.95f), rand.random(1.1f, 2.1f), tmp);
                            if(rand.chance(0.5f)) drop(px, py, ang + rand.range(30f), rand.random(0.2f, 0.6f), rand.random(1.4f, 2.4f), tmp);
                            if(!ringDone || rand.chance(0.25f)){
                                ripple(px, py, 2f, 7f + size * 1.5f, tmp);
                                ringDone = true;
                            }
                        }
                        case FL_DUSTY -> {
                            dust(px, py, ang, size, tmp, 0.65f);
                            if(rand.chance(0.6f)) Props.pebble(px, py, ang, tmp, 0.8f);
                        }
                        case FL_METAL -> {
                            floorSpark(px, py, ang, rand.random(1.2f, 2.4f), rand.random(10f, 18f), tmp);
                            if(rand.chance(0.35f)) Props.pebble(px, py, ang, tmp, 0.6f);
                            if(rand.chance(0.3f)) dust(px, py, ang, size, tmp, 0.25f);
                        }
                        default -> {
                            Props.pebble(px, py, ang, tmp, 1f);
                            if(rand.chance(0.5f)) dust(px, py, ang, size, tmp, 0.3f);
                        }
                    }
                }
            }
        }
    }

    /** Облачко пыли цвета пола (чуть светлее, чтобы читалось на нём же), расползается и оседает. */
    static void dust(float x, float y, float ang, int size, Color base, float alpha){
        Puff p = obtain(DUST, x, y, rand.random(34f, 58f), zDust);
        float spd = rand.random(0.25f, 0.7f);
        p.vx = Mathf.cosDeg(ang) * spd;
        p.vy = Mathf.sinDeg(ang) * spd;
        p.drag = 0.06f;
        p.r0 = rand.random(1.8f, 3f);
        p.r1 = rand.random(5.5f, 8.5f) * (0.8f + Mathf.sqrt(size) * 0.25f);
        //оттенок пола сохраняется: осветление белым на треть (раньше — на 40 % к бежевому, и пыль на любом полу была кремовой);
        //на 20 % пыль на светлом песке сливалась с ним; объём даёт ещё тёмная подложка в draw
        color(p, Mathf.lerp(base.r, 1f, 0.35f), Mathf.lerp(base.g, 1f, 0.35f), Mathf.lerp(base.b, 1f, 0.35f), Math.min(1f, alpha * 1.25f));
    }

    /** Искра от металлического пола — его цвета: оттенок пола на полной яркости, разбавленный белым
     *  (серый металл даёт бело-голубоватые искры, жёлтые плиты — жёлтые). Аддитивная, поэтому тёмный цвет не годится. */
    static void floorSpark(float x, float y, float ang, float speed, float lifetime, Color c){
        Puff p = spark(x, y, ang, speed, lifetime);
        float v = Math.max(c.r, Math.max(c.g, c.b));
        float k = v > 0.01f ? 1f / v : 1f;
        color(p, Mathf.lerp(c.r * k, 1f, 0.4f), Mathf.lerp(c.g * k, 1f, 0.4f), Mathf.lerp(c.b * k, 1f, 0.4f), 1f);
    }

    static Puff spark(float x, float y, float ang, float speed, float lifetime){
        Puff p = obtain(SPARK, x, y, lifetime, zGlow);
        p.vx = Mathf.cosDeg(ang) * speed;
        p.vy = Mathf.sinDeg(ang) * speed;
        p.drag = 0.08f;
        p.r0 = rand.random(1.6f, 3f);
        color(p, 1f, rand.random(0.72f, 0.9f), rand.random(0.35f, 0.55f), 1f);
        return p;
    }

    /** Капля: летит по дуге с условной высотой z, на «приземлении» исчезает. */
    static void drop(float x, float y, float ang, float speed, float vz, Color c){
        Puff p = obtain(DROP, x, y, 90f, zDrop);
        p.vx = Mathf.cosDeg(ang) * speed;
        p.vy = Mathf.sinDeg(ang) * speed;
        p.vz = vz;
        p.z = 0.5f;
        p.drag = 0.01f;
        p.r0 = rand.random(0.55f, 1f);
        color(p, Mathf.lerp(c.r, 1f, 0.25f), Mathf.lerp(c.g, 1f, 0.25f), Mathf.lerp(c.b, 1f, 0.25f), 0.9f);
    }

    /** Расходящийся круг на поверхности жидкости. */
    static void ripple(float x, float y, float r0, float r1, Color c){
        Puff p = obtain(RING, x, y, rand.random(26f, 38f), zRing);
        p.r0 = r0;
        p.r1 = r1;
        color(p, Mathf.lerp(c.r, 1f, 0.4f), Mathf.lerp(c.g, 1f, 0.4f), Mathf.lerp(c.b, 1f, 0.4f), 0.55f);
    }

    /** Всплеск от упавшего в жидкость осколка/ресурса/гильзы: круг + пара капель. size — размер предмета в мире. */
    static void splash(float x, float y, Floor f, float size){
        if(!FxSettings.on()) return;
        liquidColor(f, tmp);
        ripple(x, y, size * 0.3f, size * 0.9f + 3f, tmp);
        int n = size > 4f ? 3 : 1;
        for(int i = 0; i < n; i++){
            drop(x, y, rand.random(360f), rand.random(0.15f, 0.45f), rand.random(0.7f, 1.4f), tmp);
        }
    }

    /** Дымок от крупного раскалённого обломка (Shards): тоньше и светлее дыма горящего юнита, гаснет вместе с жаром. */
    static void debrisSmoke(float x, float y, float size, float heat){
        Puff p = obtain(SMOKE, x + rand.range(size * 0.25f), y + rand.range(size * 0.25f), rand.random(50f, 80f), zSmokeGround);
        p.vx = rand.range(0.05f) + 0.08f;
        p.vy = rand.range(0.05f) + 0.2f;
        p.drag = 0.012f;
        p.r0 = 1f + size * 0.12f;
        p.r1 = 3f + size * 0.55f;
        float g = rand.random(0.34f, 0.44f);
        color(p, g, g * 0.97f, g * 0.95f, 0.3f + heat * 0.3f);
    }

    // ---------- дым повреждённых юнитов ----------

    static float smokeAmount, smokeDt;
    static final Cons<Unit> smokeUnit = Puffs::smokeUnit;

    static void smokeUnit(Unit u){
        if(u.dead) return;
        UnitType type = u.type;
        if(type == null || type instanceof MissileUnitType) return;
        float hf = u.healthf();
        if(hf >= 0.5f || hf <= 0f) return;
        if(u.inFogTo(Vars.player.team())) return;

        //0 на половине здоровья → 1 при смерти
        float sev = Mathf.clamp((0.5f - hf) / 0.5f);
        float hit = u.hitSize;
        float sizeScl = Mathf.clamp(Mathf.sqrt(hit / 8f), 0.7f, 3f);
        float rate = (0.03f + 0.13f * sev) * sizeScl * smokeAmount;
        boolean air = u.isFlying();

        if(rand.chance(rate * smokeDt)){
            float sx = u.x + rand.range(hit * 0.28f), sy = u.y + rand.range(hit * 0.28f);
            Puff p = obtain(SMOKE, sx, sy, rand.random(70f, 110f) * (0.8f + sizeScl * 0.2f), air ? zSmokeAir : zSmokeGround);
            //дым наследует малую часть скорости юнита (у авиации отстаёт → шлейф) и уходит «вверх» экрана по ветру:
            //на стенде облачка, стоявшие на месте, ложились серым на серый корпус и были не видны
            p.vx = u.vel.x * 0.15f + rand.range(0.05f) + 0.1f;
            p.vy = u.vel.y * 0.15f + rand.range(0.05f) + 0.24f;
            p.drag = 0.012f;
            p.r0 = 2f + hit * 0.12f;
            p.r1 = 5f + hit * 0.5f * (0.85f + sev * 0.3f);
            //чем хуже юниту, тем дым гуще и темнее; совсем чёрным не делаем — на тёмном полу его не было бы видно
            float g = rand.random(0.5f, 0.6f) - sev * 0.18f;
            color(p, g, g * 0.97f, g * 0.95f, 0.55f + sev * 0.3f);
        }

        //меньше четверти здоровья: тлеющие угольки и редкие искры
        if(hf < 0.25f){
            float s2 = Mathf.clamp((0.25f - hf) / 0.25f);
            if(rand.chance((0.03f + 0.07f * s2) * sizeScl * smokeAmount * smokeDt)){
                Puff p = obtain(EMBER, u.x + rand.range(hit * 0.25f), u.y + rand.range(hit * 0.25f), rand.random(16f, 28f), zGlow);
                p.vx = u.vel.x * 0.4f + rand.range(0.15f);
                p.vy = u.vel.y * 0.4f + rand.range(0.15f);
                p.drag = 0.05f;
                p.r0 = 0.8f + hit * 0.05f;
                p.r1 = 1.6f + hit * 0.09f;
                color(p, 1f, rand.random(0.42f, 0.6f), 0.15f, 0.85f);
            }
            if(rand.chance(0.012f * (0.5f + s2) * sizeScl * smokeAmount * smokeDt)){
                int n = rand.random(1, 3);
                for(int i = 0; i < n; i++){
                    spark(u.x + rand.range(hit * 0.2f), u.y + rand.range(hit * 0.2f), rand.random(360f), rand.random(0.9f, 1.8f), rand.random(9f, 15f));
                }
            }
        }
    }

    // ---------- обновление и отрисовка ----------

    static void update(Puff p, float dt){
        float drag = Math.max(0f, 1f - p.drag * dt);
        p.vx *= drag;
        p.vy *= drag;
        p.x += p.vx * dt;
        p.y += p.vy * dt;
        if(p.kind == SMOKE || p.kind == DUST){
            //ветер погоды (Atmos): дым и пыль сносит, тем сильнее, чем дольше частица в воздухе
            float w = Math.min(1f, p.life / 30f);
            p.x += Atmos.windX * w * dt;
            p.y += Atmos.windY * w * dt;
        }
        if(p.kind == DROP){
            p.vz -= 0.11f * dt;
            p.z += p.vz * dt;
            if(p.z <= 0f){
                p.active = false;
                alive--;
                return;
            }
        }
        p.life += dt;
        if(p.life >= p.lifetime){
            p.active = false;
            alive--;
        }
    }

    static void draw(){
        float paused = Vars.state.isPaused() ? 0f : 1f;
        float dt = Time.delta * paused;

        //источник дыма опрашиваем каждый кадр, но только юнитов в кадре
        smokeAmount = amount(FxSettings.smoke);
        if(smokeAmount > 0f && dt > 0f && !Vars.state.isMenu()){
            smokeDt = dt;
            Core.camera.bounds(view);
            Groups.unit.intersect(view.x - 24f, view.y - 24f, view.width + 48f, view.height + 48f, smokeUnit);
        }

        if(alive <= 0) return;
        boolean show = FxSettings.on();
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(32f);
        TextureRegion softTex = soft();

        for(int i = 0; i < cap; i++){
            Puff p = ring[i];
            if(!p.active) continue;
            if(dt > 0f) update(p, dt);
            if(!p.active || !show || !view.contains(p.x, p.y)) continue;

            float fin = Mathf.clamp(p.life / p.lifetime), fout = 1f - fin;
            Draw.z(p.layer);
            switch(p.kind){
                case DUST, SMOKE -> {
                    float rad = Mathf.lerp(p.r0, p.r1, 1f - (1f - fin) * (1f - fin));
                    //быстро появиться, долго таять
                    //пыль быстро появляется и долго тает; дым держится плотным дольше (линейно), иначе к середине жизни его уже не видно
                    float alpha = p.a * Mathf.clamp(fin * 8f) * (p.kind == SMOKE ? fout : fout * fout);
                    if(p.kind == DUST){
                        //пыль того же цвета, что и пол (песок, снег), на стенде не читалась: тёмная подложка со сдвигом вниз даёт облачку объём
                        Draw.color(p.r * 0.5f, p.g * 0.47f, p.b * 0.45f, alpha * 0.7f);
                        Draw.rect(softTex, p.x + rad * 0.1f, p.y - rad * 0.25f, rad * 2f, rad * 1.8f, p.rot + fin * 40f);
                    }
                    Draw.color(p.r, p.g, p.b, alpha);
                    Draw.rect(softTex, p.x, p.y, rad * 2f, rad * 2f, p.rot + fin * 40f);
                }
                case EMBER -> {
                    float rad = Mathf.lerp(p.r0, p.r1, fin);
                    Draw.blend(Blending.additive);
                    Draw.color(p.r, p.g * fout + 0.2f * fin, p.b, p.a * fout);
                    Draw.rect(softTex, p.x, p.y, rad * 2f, rad * 2f);
                    Draw.blend();
                }
                case SPARK -> {
                    float len = p.r0 * (0.4f + fout) * Math.min(1f, Mathf.len(p.vx, p.vy) + 0.3f);
                    //остывает равномерным потемнением, а не сдвигом к красному: искра цвета пола должна остаться его цвета
                    float cool = 0.55f + 0.45f * fout;
                    Draw.color(p.r * cool, p.g * cool, p.b * cool, p.a * Mathf.clamp(fout * 1.5f));
                    Lines.stroke(0.7f);
                    Lines.lineAngle(p.x, p.y, Mathf.angle(p.vx, p.vy), len);
                }
                case DROP -> {
                    //высота — сдвигом вверх по экрану (как у ванильных брызг), тени нет: капли крошечные
                    Draw.color(p.r, p.g, p.b, p.a);
                    Fill.circle(p.x, p.y + p.z * 0.7f, p.r0);
                }
                case RING -> {
                    float rad = Mathf.lerp(p.r0, p.r1, 1f - fout * fout);
                    Draw.color(p.r, p.g, p.b, p.a * fout);
                    Lines.stroke(0.9f * fout + 0.3f);
                    Lines.circle(p.x, p.y, rad);
                }
                default -> {}
            }
        }

        Draw.reset();
        Draw.z(z);
    }
}
