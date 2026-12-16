package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Gl;
import arc.graphics.Mesh;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.Texture.TextureFilter;
import arc.graphics.Texture.TextureWrap;
import arc.graphics.VertexAttribute;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.ScreenQuad;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.FrameBuffer;
import arc.graphics.gl.Shader;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.struct.IntMap;
import arc.struct.IntSet;
import arc.struct.Seq;
import arc.util.Log;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.entities.bullet.BulletType;
import mindustry.entities.bullet.ContinuousBulletType;
import mindustry.entities.bullet.LaserBulletType;
import mindustry.entities.effect.MultiEffect;
import mindustry.entities.effect.WrapEffect;
import mindustry.game.EventType.TileChangeEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Bullet;
import mindustry.gen.Drawc;
import mindustry.gen.EffectState;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.graphics.LightRenderer;
import mindustry.graphics.Pal;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.Wall;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.environment.StaticWall;

import java.lang.reflect.Field;

/**
 * Свет с тенями (проба 0.9).
 * <ul>
 * <li>Ночь: источники света самой игры (освещатели, ядра, прожектора эффектов) рисуются не ванильным кругом, а с тенями
 *     от стен и крупных построек — мягкими, с полутенью. Круги забираются из списка {@code renderer.lights} и кладутся
 *     в тот же буфер света, поэтому темнота, цвет и яркость — как в игре.</li>
 * <li>Вспышки (попадания, взрывы, выстрелы, молнии, лазеры) светят вокруг себя — днём тоже — с тенями.</li>
 * <li>Стороны блоков, открытые к свету, светлее, противоположные — темнее.</li>
 * </ul>
 * Заслоны — поле расстояний по видимым тайлам (считается на процессоре, только когда меняется кусок мира или постройки).
 */
final class Lights{
    /** Радиусы меньше — мелочь (пули): им тени не считаем, рисует игра. */
    static final float minRadius = 24f;
    /** Насколько тайлов поле расстояний шире экрана: свет из-за края тоже отбрасывает тени. */
    static final int margin = 24;
    static final float lampSize = 14f, flashSize = 6f;
    static final int maxLamps = 96, maxFlash = 48, maxNight = maxLamps + maxFlash;
    static final int floats = 9;

    static boolean tried, broken;
    static Shader shader, mixShader;
    static Mesh mesh;
    static ScreenQuad quad;
    static FrameBuffer flashBuffer;

    static float flashAmount, lampShadow, relief, fade;
    static int steps, div, nightCap, flashCap;

    // ---------- для стенда ----------
    static int statLamps, statFlashes, statBuilds;

    static final Rect view = new Rect();
    static final float[] nightVerts = new float[maxNight * 4 * floats], flashVerts = new float[maxFlash * 4 * floats];
    static int nightCount, flashVertCount;

    private Lights(){}

    static void init(){
        Events.run(Trigger.draw, Lights::onDraw);
        Events.on(TileChangeEvent.class, e -> dirty = true);
        Events.on(WorldLoadEvent.class, e -> {
            fieldW = 0;
            dirty = true;
            fieldFrame = -1;
        });
    }

    static void onDraw(){
        if(broken || !FxSettings.on() || Vars.state.isMenu() || Vars.renderer.pixelate || Vars.disableUI) return;
        flashAmount = FxSettings.get(FxSettings.flash) / 100f;
        lampShadow = Math.min(FxSettings.get(FxSettings.lampShadows) / 100f * 0.85f, 1f);
        relief = FxSettings.get(FxSettings.relief) / 100f;
        boolean dark = nightLights();
        boolean lamps = dark && (lampShadow > 0f || relief > 0f);
        if(flashAmount <= 0f && !lamps) return;
        if(Core.graphics.getWidth() < 8 || Core.graphics.getHeight() < 8) return;

        //на сильном отдалении теней не различить, а поле расстояний пришлось бы считать по всей карте
        Core.camera.bounds(view);
        float tilePx = Vars.tilesize * Core.graphics.getWidth() / Math.max(view.width, 1f);
        fade = Mathf.clamp((tilePx - 3f) / 2f);
        if(fade <= 0f) return;

        boolean fine = FxSettings.get(FxSettings.quality) >= 1;
        steps = fine ? 40 : 24;
        div = fine ? 2 : 4;
        nightCap = fine ? maxLamps : 32;
        flashCap = fine ? maxFlash : 20;

        flashes = 0;
        if(flashAmount > 0f) collectFlashes();
        statFlashes = flashes;
        if(!lamps && flashes == 0) return;
        if(!ready()) return;

        float z = Draw.z();
        //перед самым выводом света: к этому моменту все круги кадра уже набраны;
        //вспышки ночью попадают туда же и без теней от ламп — иначе слой темноты их гасил бы
        if(dark) Draw.draw(Layer.light - 0.5f, Lights::night);
        if(flashes > 0) Draw.draw(Shadows.zCast + 0.5f, Lights::day);
        Draw.z(z);
    }

    /** Игра в этом кадре выводит слой света (ночь, «Освещение» включено). */
    static boolean nightLights(){
        return Vars.state.rules.lighting && Vars.renderer.drawLight && Vars.enableLight
            && Core.settings.getBool("lighting") && Vars.renderer.lights.enabled();
    }

    static boolean ready(){
        if(!tried){
            tried = true;
            try{
                shader = new Shader(Vars.tree.get("shaders/sfx-light.vert"), Vars.tree.get("shaders/sfx-light.frag"));
                mixShader = new Shader(Vars.tree.get("shaders/sfx-screen.vert"), Vars.tree.get("shaders/sfx-flashmix.frag"));
                quad = new ScreenQuad();
                int quads = Math.max(maxNight, maxFlash);
                mesh = new Mesh(false, quads * 4, quads * 6, VertexAttribute.position, VertexAttribute.color,
                    new VertexAttribute(4, "a_light"), new VertexAttribute(2, "a_params"));
                short[] indices = new short[quads * 6];
                for(int i = 0, v = 0; i < indices.length; i += 6, v += 4){
                    indices[i] = (short)v;
                    indices[i + 1] = (short)(v + 1);
                    indices[i + 2] = (short)(v + 2);
                    indices[i + 3] = (short)(v + 2);
                    indices[i + 4] = (short)(v + 3);
                    indices[i + 5] = (short)v;
                }
                mesh.setIndices(indices);
            }catch(Throwable t){
                Log.err("[VFX+] light shaders failed to compile, lights disabled", t);
                broken = true;
            }
        }
        return !broken;
    }

    // ==================== поле расстояний ====================

    static long fieldFrame = -1, checkedFrame;
    static boolean dirty = true;
    /** Начало (в тайлах), размер (в тайлах) и отсчётов на тайл. */
    static int fieldX, fieldY, fieldW, fieldH, sub;
    /** По тайлу: 0 — не заслон, 1 — постройка, 2 — стена (рельеф или защитная). */
    static byte[] solid = {}, scanned = {};
    static boolean anySolid;
    static Pixmap sdfPix, reliefPix;
    static Texture sdfTex, reliefTex;

    static void field(){
        long frame = Core.graphics.getFrameId();
        if(frame == fieldFrame) return;
        fieldFrame = frame;

        Core.camera.bounds(view);
        float ts = Vars.tilesize;
        //кусками по 8 тайлов: при движении камеры пересчёт изредка
        int x = Mathf.floor((view.x / ts - margin) / 8f) * 8, y = Mathf.floor((view.y / ts - margin) / 8f) * 8;
        int w = Mathf.ceil((view.width / ts + margin * 2 + 8) / 8f) * 8, h = Mathf.ceil((view.height / ts + margin * 2 + 8) / 8f) * 8;
        boolean moved = x != fieldX || y != fieldY || w != fieldW || h != fieldH;
        //двери открываются без событий — их ловит проверка раз в 10 кадров
        if(!moved && !dirty && frame - checkedFrame < 10) return;
        checkedFrame = frame;

        if(scanned.length < w * h) scanned = new byte[w * h];
        boolean changed = scan(x, y, w, h) || moved;
        dirty = false;
        if(!changed) return;

        fieldX = x;
        fieldY = y;
        fieldW = w;
        fieldH = h;
        sub = w <= 224 && h <= 224 ? 2 : 1;
        if(solid.length < w * h) solid = new byte[w * h];
        System.arraycopy(scanned, 0, solid, 0, w * h);
        build();
    }

    /** Заслоны куска мира в scanned; true — отличаются от тех, по которым построено поле. */
    static boolean scan(int x0, int y0, int w, int h){
        boolean changed = false;
        Team team = Vars.player == null ? null : Vars.player.team();
        boolean same = x0 == fieldX && y0 == fieldY && w == fieldW && h == fieldH;
        for(int j = 0; j < h; j++){
            for(int i = 0; i < w; i++){
                byte v = 0;
                Tile tile = Vars.world.tile(x0 + i, y0 + j);
                if(tile != null){
                    Block block = tile.block();
                    if(!block.isAir()){
                        Building build = tile.build;
                        boolean hidden = build != null && team != null && !build.wasVisible && build.inFogTo(team);
                        if(!hidden && Shadows.height(block, build) >= 5f){
                            v = (byte)(block instanceof Wall || block instanceof StaticWall ? 2 : 1);
                        }
                    }
                }
                int k = j * w + i;
                scanned[k] = v;
                if(same && solid[k] != v) changed = true;
            }
        }
        return changed;
    }

    static float[] edgeOut = {}, edgeIn = {}, line = {}, lineOut = {}, hull = {};
    static int[] peaks = {};

    static void build(){
        statBuilds++;
        int w = fieldW * sub, h = fieldH * sub, n = w * h;
        anySolid = false;
        for(int k = 0; k < fieldW * fieldH; k++){
            if(solid[k] != 0){
                anySolid = true;
                break;
            }
        }
        if(edgeOut.length < n){
            edgeOut = new float[n];
            edgeIn = new float[n];
        }
        int side = Math.max(w, h) + 1;
        if(line.length < side){
            line = new float[side];
            lineOut = new float[side];
            hull = new float[side + 1];
            peaks = new int[side];
        }

        if(sdfPix == null || sdfPix.width != w || sdfPix.height != h){
            if(sdfPix != null){
                sdfPix.dispose();
                sdfTex.dispose();
                sdfTex = null;
            }
            sdfPix = new Pixmap(w, h);
        }
        if(reliefPix == null || reliefPix.width != fieldW || reliefPix.height != fieldH){
            if(reliefPix != null){
                reliefPix.dispose();
                reliefTex.dispose();
                reliefTex = null;
            }
            reliefPix = new Pixmap(fieldW, fieldH);
        }

        if(anySolid){
            //квадраты расстояний: снаружи — до ближайшего занятого отсчёта, внутри — до ближайшего свободного
            for(int j = 0; j < h; j++){
                for(int i = 0; i < w; i++){
                    boolean s = solid[(j / sub) * fieldW + i / sub] != 0;
                    edgeOut[j * w + i] = s ? 0f : 1e8f;
                    edgeIn[j * w + i] = s ? 1e8f : 0f;
                }
            }
            transform(edgeOut, w, h);
            transform(edgeIn, w, h);
        }

        float unit = (float)Vars.tilesize / sub;
        for(int j = 0; j < h; j++){
            for(int i = 0; i < w; i++){
                float d = 64f;
                if(anySolid){
                    int k = j * w + i;
                    //граница — посередине между отсчётами
                    d = edgeOut[k] > 0f ? (Mathf.sqrt(edgeOut[k]) - 0.5f) * unit : -(Mathf.sqrt(edgeIn[k]) - 0.5f) * unit;
                }
                int v = (int)(Mathf.clamp((d + 16f) / 80f) * 255f + 0.5f);
                //во внутреннем углу («лесенка» скалы) — куда от угла смотрит открытая сторона: шейдер
                //считает такой угол косым краем, иначе в уступах остаются чёрные точки
                int nx = 128, ny = 128;
                if(sub == 2 && solid[(j / 2) * fieldW + i / 2] == 0){
                    int sx = (i & 1) == 0 ? -1 : 1, sy = (j & 1) == 0 ? -1 : 1;
                    if(blocked(i / 2 + sx, j / 2) && blocked(i / 2, j / 2 + sy)){
                        nx = 128 - 127 * sx;
                        ny = 128 - 127 * sy;
                    }
                }
                sdfPix.setRaw(i, j, v << 24 | nx << 16 | ny << 8 | 255);
            }
        }

        for(int j = 0; j < fieldH; j++){
            for(int i = 0; i < fieldW; i++){
                byte s = solid[j * fieldW + i];
                int rgba = 0;
                if(s != 0){
                    int v = s == 2 ? 255 : 128;
                    int left = open(i - 1, j) ? v : 0, right = open(i + 1, j) ? v : 0;
                    int down = open(i, j - 1) ? v : 0, up = open(i, j + 1) ? v : 0;
                    rgba = left << 24 | right << 16 | down << 8 | up;
                }
                reliefPix.setRaw(i, j, rgba);
            }
        }

        if(sdfTex == null){
            sdfTex = new Texture(sdfPix);
            sdfTex.setFilter(TextureFilter.linear);
            sdfTex.setWrap(TextureWrap.clampToEdge);
        }else{
            sdfTex.draw(sdfPix);
        }
        if(reliefTex == null){
            reliefTex = new Texture(reliefPix);
            reliefTex.setFilter(TextureFilter.nearest);
            reliefTex.setWrap(TextureWrap.clampToEdge);
        }else{
            reliefTex.draw(reliefPix);
        }
    }

    static boolean open(int i, int j){
        return i >= 0 && j >= 0 && i < fieldW && j < fieldH && solid[j * fieldW + i] == 0;
    }

    static boolean blocked(int i, int j){
        return i >= 0 && j >= 0 && i < fieldW && j < fieldH && solid[j * fieldW + i] != 0;
    }

    /** Точное евклидово преобразование расстояний (Felzenszwalb–Huttenlocher): по столбцам, затем по строкам. */
    static void transform(float[] grid, int w, int h){
        for(int i = 0; i < w; i++){
            for(int j = 0; j < h; j++) line[j] = grid[j * w + i];
            transformLine(h);
            for(int j = 0; j < h; j++) grid[j * w + i] = lineOut[j];
        }
        for(int j = 0; j < h; j++){
            System.arraycopy(grid, j * w, line, 0, w);
            transformLine(w);
            System.arraycopy(lineOut, 0, grid, j * w, w);
        }
    }

    static void transformLine(int n){
        int k = 0;
        peaks[0] = 0;
        hull[0] = -1e20f;
        hull[1] = 1e20f;
        for(int q = 1; q < n; q++){
            float s = cross(q, peaks[k]);
            while(k > 0 && s <= hull[k]){
                k--;
                s = cross(q, peaks[k]);
            }
            k++;
            peaks[k] = q;
            hull[k] = s;
            hull[k + 1] = 1e20f;
        }
        k = 0;
        for(int q = 0; q < n; q++){
            while(hull[k + 1] < q) k++;
            float dx = q - peaks[k];
            lineOut[q] = dx * dx + line[peaks[k]];
        }
    }

    /** Где пересекаются параболы с вершинами в q и p. */
    static float cross(int q, int p){
        return (float)(((line[q] + (double)q * q) - (line[p] + (double)p * p)) / (2.0 * (q - p)));
    }

    // ==================== свет игры (ночь) ====================

    /** Закрытые поля списка кругов у текущего рендера света (ванильного или подменного из клиента). */
    static final class Access{
        final Field circles, index, region;
        Field x, y, color, radius;

        Access(Class<?> type) throws NoSuchFieldException{
            circles = open(type, "circles");
            index = open(type, "circleIndex");
            region = open(type, "circleRegion");
        }

        static Field open(Class<?> type, String name) throws NoSuchFieldException{
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        }

        void item(Class<?> type) throws NoSuchFieldException{
            x = open(type, "x");
            y = open(type, "y");
            color = open(type, "color");
            radius = open(type, "radius");
        }
    }

    static Class<?> accessType;
    static Access access;
    static boolean nightBroken, custom;
    static final IntSet flying = new IntSet();
    static float[] candX = {}, candY = {}, candR = {}, candColor = {}, candScore = {};
    static int[] candIndex = {};
    static boolean[] taken = {};
    static TextureRegion circle;

    static final Runnable nightRun = () -> {
        try{
            Draw.flush();
            //смешивание и уравнение уже выставлены рендером света игры — не трогаем
            render(nightVerts, nightCount, false, circle);
        }catch(Throwable t){
            Log.err("[VFX+] night lights failed, disabled", t);
            broken = true;
        }
    };

    static void night(){
        if(broken) return;
        nightCount = 0;
        try{
            field();
            if(!nightBroken) takeCircles();
        }catch(Throwable t){
            Log.err("[VFX+] game light shadows are not available with this light renderer", t);
            nightBroken = true;
        }
        try{
            //вспышки ночью разгоняют темноту: тот же буфер света
            //(кастомный свет клиента включён и днём — там добавка в буфер задвоила бы вспышку)
            float ox = fieldX * Vars.tilesize - Vars.tilesize / 2f, oy = fieldY * Vars.tilesize - Vars.tilesize / 2f;
            float alpha = (custom ? 1f / 3f : 1f) * Math.min(flashAmount, 1.5f) * fade;
            int add = Vars.state.rules.ambientLight.a > 0.0001f ? flashes : 0;
            for(int i = 0; i < add && nightCount < maxNight; i++){
                float a = Math.min(fpow[i] * alpha * 0.6f, 1f);
                put(nightVerts, nightCount++, fx[i] - ox, fy[i] - oy, fr[i] * 1.15f, Color.toFloatBits(fcr[i], fcg[i], fcb[i], a),
                    clear(fx[i], fy[i]), flashSize, 0.9f);
            }
            if(nightCount == 0) return;
            if(circle == null) circle = Core.atlas.find("circle-shadow");
            Vars.renderer.lights.add(nightRun);
        }catch(Throwable t){
            Log.err("[VFX+] night lights failed, disabled", t);
            broken = true;
        }
    }

    /** Забрать из списка рендера света те круги, которые нарисуем с тенями сами. */
    static void takeCircles() throws Exception{
        LightRenderer lights = Vars.renderer.lights;
        if(accessType != lights.getClass()){
            accessType = lights.getClass();
            custom = accessType != LightRenderer.class;
            access = new Access(accessType);
        }
        statLamps = 0;
        if(lampShadow <= 0f && relief <= 0f) return;
        Object[] items = ((Seq<?>)access.circles.get(lights)).items;
        int n = access.index.getInt(lights);
        if(n <= 0) return;
        if(access.x == null) access.item(items[0].getClass());
        TextureRegion region = (TextureRegion)access.region.get(lights);
        circle = region != null ? region : Core.atlas.find("circle-shadow");

        if(candX.length < n){
            int size = Math.max(n, candX.length * 2);
            candX = new float[size];
            candY = new float[size];
            candR = new float[size];
            candColor = new float[size];
            candScore = new float[size];
            candIndex = new int[size];
            taken = new boolean[size];
        }

        //свет летящих не заслоняется стенами
        flying.clear();
        Groups.unit.each(flyers);

        float cx = view.x + view.width / 2f, cy = view.y + view.height / 2f;
        int count = 0;
        for(int i = 0; i < n; i++){
            taken[i] = false;
            Object c = items[i];
            float r = access.radius.getFloat(c);
            if(r < minRadius) continue;
            float x = access.x.getFloat(c), y = access.y.getFloat(c);
            if(x + r < view.x || y + r < view.y || x - r > view.x + view.width || y - r > view.y + view.height) continue;
            if(flying.contains(key(x, y))) continue;
            candX[count] = x;
            candY[count] = y;
            candR[count] = r;
            candColor[count] = access.color.getFloat(c);
            //крупные важнее, из равных — ближние к центру
            candScore[count] = r * 1000f - Mathf.dst(x, y, cx, cy);
            candIndex[count] = i;
            count++;
        }
        if(count == 0) return;

        float ox = fieldX * Vars.tilesize - Vars.tilesize / 2f, oy = fieldY * Vars.tilesize - Vars.tilesize / 2f;
        int use = Math.min(count, nightCap);
        for(int k = 0; k < use; k++){
            int best = k;
            if(count > nightCap){
                for(int i = k + 1; i < count; i++){
                    if(candScore[i] > candScore[best]) best = i;
                }
                swap(k, best);
            }
            float color = candColor[k];
            if(custom) color = scaleAlpha(color, 1f / 3f);
            put(nightVerts, nightCount++, candX[k] - ox, candY[k] - oy, candR[k], color,
                clear(candX[k], candY[k]), lampSize, lampShadow * fade);
            taken[candIndex[k]] = true;
        }
        statLamps = use;

        //оставшиеся — в начало списка; объекты только меняем местами (это пул игры)
        int write = 0;
        for(int i = 0; i < n; i++){
            if(taken[i]) continue;
            if(write != i){
                Object tmp = items[write];
                items[write] = items[i];
                items[i] = tmp;
            }
            write++;
        }
        access.index.setInt(lights, write);
    }

    static final Cons<Unit> flyers = u -> {
        if(u.isFlying()) flying.add(key(u.x, u.y));
    };

    static int key(float x, float y){
        return Float.floatToIntBits(x) * 31 + Float.floatToIntBits(y);
    }

    static void swap(int a, int b){
        if(a == b) return;
        float x = candX[a], y = candY[a], r = candR[a], c = candColor[a], s = candScore[a];
        int i = candIndex[a];
        candX[a] = candX[b];
        candY[a] = candY[b];
        candR[a] = candR[b];
        candColor[a] = candColor[b];
        candScore[a] = candScore[b];
        candIndex[a] = candIndex[b];
        candX[b] = x;
        candY[b] = y;
        candR[b] = r;
        candColor[b] = c;
        candScore[b] = s;
        candIndex[b] = i;
    }

    static final Color tmpColor = new Color();

    static float scaleAlpha(float packed, float scale){
        tmpColor.abgr8888(packed);
        tmpColor.a *= scale;
        return tmpColor.toFloatBits();
    }

    /** «Мёртвая зона» у источника: свет постройки (ядро, турель) не заслоняется ею же. */
    static float clear(float x, float y){
        Tile tile = Vars.world.tileWorld(x, y);
        if(tile == null || tile.block().isAir() || Shadows.height(tile.block(), tile.build) < 5f) return 4f;
        return tile.block().size * Vars.tilesize * 0.72f + 2f;
    }

    static void put(float[] verts, int quadIndex, float x, float y, float r, float color, float clear, float size, float shadow){
        int k = quadIndex * 4 * floats;
        for(int c = 0; c < 4; c++){
            float vx = c == 0 || c == 3 ? x - r : x + r, vy = c < 2 ? y - r : y + r;
            verts[k++] = vx;
            verts[k++] = vy;
            verts[k++] = color;
            verts[k++] = x;
            verts[k++] = y;
            verts[k++] = r;
            verts[k++] = clear;
            verts[k++] = size;
            verts[k++] = anySolid ? shadow : 0f;
        }
    }

    static void render(float[] verts, int count, boolean flash, TextureRegion region){
        if(count == 0 || sdfTex == null) return;
        float ts = Vars.tilesize;
        shader.bind();
        shader.setUniformMatrix4("u_proj", Draw.proj());
        shader.setUniformf("u_origin", fieldX * ts - ts / 2f, fieldY * ts - ts / 2f);
        shader.setUniformf("u_size", fieldW * ts, fieldH * ts);
        shader.setUniformf("u_tiles", fieldW, fieldH);
        shader.setUniformf("u_steps", steps);
        shader.setUniformf("u_bevel", anySolid ? relief * fade : 0f);
        shader.setUniformf("u_flash", flash ? 1f : 0f);
        shader.setUniformf("u_region", region.u, region.v, region.u2, region.v2);
        shader.setUniformi("u_circle", 0);
        shader.setUniformi("u_sdf", 1);
        shader.setUniformi("u_relief", 2);
        reliefTex.bind(2);
        sdfTex.bind(1);
        //последним — нулевой: активным должен остаться он, иначе батч привяжет атлас не туда
        region.texture.bind(0);
        mesh.setVertices(verts, 0, count * 4 * floats);
        mesh.render(shader, Gl.triangles, 0, count * 6);
    }

    // ==================== вспышки ====================

    /** Как светит эффект: радиус, сила, цвет (если у самого эффекта белый) и сколько тиков. */
    static final class Spec{
        float radius, power, life;
        final Color color = new Color();
    }

    static IntMap<Spec> specs;
    static int flashes;
    static final int rawMax = 160;
    static final float[] fx = new float[rawMax], fy = new float[rawMax], fr = new float[rawMax], fpow = new float[rawMax],
        fcr = new float[rawMax], fcg = new float[rawMax], fcb = new float[rawMax];

    static void collectFlashes(){
        if(specs == null) specs = buildSpecs();
        Groups.draw.each(effects);
        Groups.bullet.each(beams);
        Blasts.lights();
        ShieldFx.lights();
        DriverFx.lights();
        Industry.lights();
        Wrecks.lights();
        //лишние — самые слабые — выбрасываем
        if(flashes > flashCap){
            for(int k = 0; k < flashCap; k++){
                int best = k;
                for(int i = k + 1; i < flashes; i++){
                    if(fpow[i] * fr[i] > fpow[best] * fr[best]) best = i;
                }
                swapFlash(k, best);
            }
            flashes = flashCap;
        }
    }

    static void swapFlash(int a, int b){
        if(a == b) return;
        for(float[] arr : new float[][]{fx, fy, fr, fpow, fcr, fcg, fcb}){
            float t = arr[a];
            arr[a] = arr[b];
            arr[b] = t;
        }
    }

    static void addFlash(float x, float y, float r, float power, Color color){
        if(x + r < view.x || y + r < view.y || x - r > view.x + view.width || y - r > view.y + view.height) return;
        //эффекты из нескольких частей и очереди попаданий в одно место — одна вспышка
        for(int i = 0; i < flashes; i++){
            if(Mathf.within(x, y, fx[i], fy[i], Math.max(7f, fr[i] * 0.25f))){
                fr[i] = Math.max(fr[i], r);
                if(power > fpow[i]){
                    fcr[i] = color.r;
                    fcg[i] = color.g;
                    fcb[i] = color.b;
                    fpow[i] = power;
                }
                return;
            }
        }
        if(flashes >= rawMax) return;
        int i = flashes++;
        fx[i] = x;
        fy[i] = y;
        fr[i] = r;
        fpow[i] = power;
        fcr[i] = color.r;
        fcg[i] = color.g;
        fcb[i] = color.b;
    }

    static final Cons<Drawc> effects = d -> {
        if(!(d instanceof EffectState)) return;
        EffectState e = (EffectState)d;
        Effect effect = e.effect;
        if(effect == null) return;
        Spec spec = specs.get(effect.id);
        if(spec == null) return;
        float life = Math.min(e.lifetime, spec.life);
        if(e.time >= life) return;
        float f = 1f - e.time / life;
        float power = spec.power * f * Mathf.sqrt(f);
        if(power < 0.05f) return;
        Color color = e.color.r + e.color.g + e.color.b > 2.95f ? spec.color : e.color;

        if(effect == Fx.lightning && e.data instanceof Seq){
            Seq<?> points = (Seq<?>)e.data;
            for(int i = 0; i < points.size; i += 3){
                Object p = points.get(i);
                if(p instanceof Vec2) addFlash(((Vec2)p).x, ((Vec2)p).y, spec.radius, power, color);
            }
            return;
        }
        float radius = spec.radius;
        //у этого эффекта «поворот» — сила взрыва
        if(effect == Fx.dynamicExplosion) radius = Mathf.clamp(36f + 34f * e.rotation, 40f, 190f);
        addFlash(e.x, e.y, radius, power, color);
    };

    static final Cons<Bullet> beams = b -> {
        BulletType type = b.type;
        float length, power;
        if(type instanceof ContinuousBulletType){
            length = ((ContinuousBulletType)type).length;
            power = 0.4f * Mathf.clamp(b.time / 8f);
        }else if(type instanceof LaserBulletType){
            length = ((LaserBulletType)type).length;
            power = 0.6f * b.fout();
        }else return;
        //настоящая длина луча (упёрся в стену) лежит в fdata
        if(b.fdata > 1f && b.fdata < length) length = b.fdata;
        if(power < 0.05f) return;
        Color color = type.hitColor.r + type.hitColor.g + type.hitColor.b > 2.95f ? type.lightColor : type.hitColor;
        float cos = Mathf.cosDeg(b.rotation()), sin = Mathf.sinDeg(b.rotation());
        int points = Mathf.clamp((int)(length / 60f) + 1, 2, 5);
        for(int i = 0; i < points; i++){
            float along = length * (i + 0.5f) / points;
            addFlash(b.x + cos * along, b.y + sin * along, 46f, power, color);
        }
    };

    static IntMap<Spec> buildSpecs(){
        IntMap<Spec> out = new IntMap<>();
        for(BulletType t : Vars.content.bullets()){
            if(t == null) continue;
            float damage = t.damage + t.splashDamage;
            if(damage < 5f) continue;
            float root = Mathf.sqrt(damage);
            float radius = Mathf.clamp(34f + t.splashDamageRadius * 1.3f + root * 4f, 30f, 180f);
            float power = Mathf.clamp(0.3f + root / 22f, 0.3f, 1f);
            Color color = t.hitColor.r + t.hitColor.g + t.hitColor.b > 2.95f ? Pal.lighterOrange : t.hitColor;
            shared(out, t.hitEffect, radius, power, color, 18f);
            shared(out, t.despawnEffect, radius * 0.85f, power * 0.8f, color, 18f);
            shared(out, t.shootEffect, Math.min(28f + root * 3f, 70f), power * 0.65f, color, 10f);
        }
        unlit(out);
        for(Block b : Vars.content.blocks()){
            if(b instanceof Turret){
                Effect shoot = ((Turret)b).shootEffect;
                if(shoot != null) shared(out, shoot, 44f, 0.5f, Pal.lighterOrange, 10f);
            }
        }
        //взрывы — своими числами, поверх того, что набралось от пуль
        exact(out, Fx.explosion, 60f, 0.7f, Pal.lighterOrange, 18f);
        exact(out, Fx.blastExplosion, 80f, 0.85f, Pal.lighterOrange, 20f);
        exact(out, Fx.flakExplosion, 52f, 0.6f, Pal.lighterOrange, 16f);
        exact(out, Fx.flakExplosionBig, 76f, 0.8f, Pal.lighterOrange, 20f);
        exact(out, Fx.plasticExplosion, 80f, 0.8f, Pal.plastaniumFront, 20f);
        exact(out, Fx.plasticExplosionFlak, 80f, 0.8f, Pal.plastaniumFront, 20f);
        exact(out, Fx.sapExplosion, 80f, 0.75f, Pal.sapBullet, 20f);
        exact(out, Fx.massiveExplosion, 130f, 1f, Pal.lighterOrange, 26f);
        exact(out, Fx.sparkExplosion, 70f, 0.8f, Pal.lighterOrange, 20f);
        exact(out, Fx.titanExplosion, 120f, 0.95f, Pal.lighterOrange, 28f);
        exact(out, Fx.titanExplosionLarge, 160f, 1f, Pal.lighterOrange, 36f);
        exact(out, Fx.titanExplosionSmall, 90f, 0.85f, Pal.lighterOrange, 22f);
        exact(out, Fx.scatheExplosion, 170f, 1f, Pal.redLight, 44f);
        exact(out, Fx.scatheExplosionSmall, 120f, 0.9f, Pal.redLight, 32f);
        exact(out, Fx.coreExplosion, 190f, 1f, Pal.lighterOrange, 50f);
        exact(out, Fx.dynamicExplosion, 80f, 0.95f, Pal.lighterOrange, 28f);
        exact(out, Fx.reactorExplosion, 190f, 1f, Pal.reactorPurple, 60f);
        exact(out, Fx.impactReactorExplosion, 190f, 1f, Pal.lighterOrange, 70f);
        exact(out, Fx.lightning, 42f, 0.55f, Pal.lancerLaser, 10f);
        exact(out, Fx.chainLightning, 42f, 0.55f, Pal.lancerLaser, 14f);
        exact(out, Fx.chainEmp, 46f, 0.6f, Pal.heal, 16f);
        return out;
    }

    /**
     * Пыль, пар и крошку производства берут и некоторые пули — но у постройки это не вспышка:
     * без этого нефтяная вышка и дробилки мигали тёплым светом от каждой пылинки.
     */
    static void unlit(IntMap<Spec> out){
        for(Block b : Vars.content.blocks()){
            for(Field field : b.getClass().getFields()){
                if(field.getType() != Effect.class) continue;
                String name = field.getName();
                if(!(name.startsWith("craft") || name.startsWith("update") || name.startsWith("drill")
                    || name.startsWith("generate") || name.startsWith("consume"))) continue;
                try{
                    drop(out, (Effect)field.get(b));
                }catch(Exception ignored){
                    //поле из безымянного класса модового блока — тогда его эффект просто останется светить
                }
            }
        }
    }

    static void drop(IntMap<Spec> out, Effect effect){
        if(effect == null) return;
        if(effect instanceof MultiEffect){
            for(Effect part : ((MultiEffect)effect).effects) drop(out, part);
        }else if(effect instanceof WrapEffect){
            drop(out, ((WrapEffect)effect).effect);
        }else{
            out.remove(effect.id);
        }
    }

    /** Эффект, общий для многих пуль, светит по самой слабой из них. Составные — разбираем на части. */
    static void shared(IntMap<Spec> out, Effect effect, float radius, float power, Color color, float life){
        if(effect instanceof Waves.Hit) effect = ((Waves.Hit)effect).original;
        if(effect == null || effect == Fx.none) return;
        if(effect instanceof MultiEffect){
            for(Effect part : ((MultiEffect)effect).effects) shared(out, part, radius, power, color, life);
            return;
        }
        if(effect instanceof WrapEffect){
            shared(out, ((WrapEffect)effect).effect, radius, power, color, life);
            return;
        }
        Spec s = out.get(effect.id);
        if(s == null){
            exact(out, effect, radius, power, color, life);
        }else{
            s.radius = Math.min(s.radius, radius);
            s.power = Math.min(s.power, power);
        }
    }

    static void exact(IntMap<Spec> out, Effect effect, float radius, float power, Color color, float life){
        Spec s = new Spec();
        s.radius = radius;
        s.power = power;
        s.life = life;
        s.color.set(color);
        out.put(effect.id, s);
    }

    /** Вспышки поверх мира: свой буфер (свет складывается), потом двумя проходами на кадр. */
    static void day(){
        if(broken) return;
        try{
            field();
            float ox = fieldX * Vars.tilesize - Vars.tilesize / 2f, oy = fieldY * Vars.tilesize - Vars.tilesize / 2f;
            float alpha = Math.min(flashAmount, 1.5f) * fade;
            //ночью те же вспышки уже разогнали темноту в буфере света — поверх добавляем меньше
            if(nightLights()) alpha *= 1f - 0.45f * Mathf.clamp(Vars.state.rules.ambientLight.a);
            flashVertCount = 0;
            for(int i = 0; i < flashes && flashVertCount < maxFlash; i++){
                put(flashVerts, flashVertCount++, fx[i] - ox, fy[i] - oy, fr[i], Color.toFloatBits(fcr[i], fcg[i], fcb[i], Math.min(fpow[i] * alpha, 1f)),
                    clear(fx[i], fy[i]), flashSize, 0.9f);
            }
            if(circle == null) circle = Core.atlas.find("circle-shadow");

            int w = Math.max(Core.graphics.getWidth() / div, 2), h = Math.max(Core.graphics.getHeight() / div, 2);
            if(flashBuffer == null){
                flashBuffer = new FrameBuffer(w, h);
            }else if(flashBuffer.getWidth() != w || flashBuffer.getHeight() != h){
                flashBuffer.resize(w, h);
            }

            Draw.flush();
            flashBuffer.begin(Color.clear);
            Gl.enable(Gl.blend);
            Gl.blendFunc(Gl.one, Gl.oneMinusSrcColor); //«экран»: наложения не уходят в белое сразу
            render(flashVerts, flashVertCount, true, circle);
            flashBuffer.end();

            Texture t = flashBuffer.getTexture();
            t.setFilter(TextureFilter.linear);
            t.bind(0);
            mixShader.bind();
            mixShader.setUniformi("u_texture", 0);
            //приёмник × (1 − тень + свет)
            Gl.blendFunc(Gl.dstColor, Gl.oneMinusSrcAlpha);
            mixShader.setUniformf("u_pass", 0f);
            quad.render(mixShader);
            Gl.blendFunc(Gl.one, Gl.one);
            mixShader.setUniformf("u_pass", 1f);
            quad.render(mixShader);
            Blending.normal.apply();
        }catch(Throwable t){
            Log.err("[VFX+] flash lights failed, disabled", t);
            Blending.normal.apply();
            broken = true;
        }
    }
}
