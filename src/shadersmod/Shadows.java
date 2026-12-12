package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Gl;
import arc.graphics.Texture.TextureFilter;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.ScreenQuad;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.FrameBuffer;
import arc.graphics.gl.Shader;
import arc.math.Mat;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec3;
import arc.struct.IntSeq;
import arc.util.Log;
import mindustry.Vars;
import mindustry.game.EventType.Trigger;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.type.Planet;
import mindustry.type.Sector;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock;
import mindustry.world.blocks.defense.Door;
import mindustry.world.blocks.defense.Wall;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.environment.Cliff;
import mindustry.world.blocks.environment.EmptyFloor;
import mindustry.world.blocks.environment.Prop;
import mindustry.world.blocks.environment.SeaBush;
import mindustry.world.blocks.environment.Seaweed;
import mindustry.world.blocks.environment.StaticTree;
import mindustry.world.blocks.environment.StaticWall;
import mindustry.world.blocks.environment.TallBlock;
import mindustry.world.blocks.environment.TreeBlock;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.draw.DrawTurret;

/**
 * Тени от построек и рельефа (0.7.0; расчёт переписан в 0.7.1; 0.8.0 — по времени суток).
 *
 * Обычно солнце вверху справа, ровно под 45° (почти как у ванильных теней авиации): тени уходят вниз-влево. В кампании
 * там, где игра меняет день и ночь, направление и длина берутся из положения солнца над сектором ({@link #sun}).
 * Всё считается на слое {@link #zCast}, в три шага:
 *   1. «карта высот» — видимый кусок мира (с запасом в сторону солнца) рисуется в свой буфер силуэтами: цвет пикселя
 *      не картинка блока, а его высота (R) — поэтому тень повторяет форму (кроны, валуны, ствол турели с поворотом);
 *      G = пустота (космос): на ней тени не лежат;
 *   2. «развёртка» (sfx-shadow.frag): для каждого текселя карты — на какой высоте проходит самый высокий заслон со
 *      стороны солнца; 3–4 прохода вдоль луча без пропусков;
 *   3. сложение (sfx-shadowmix.frag): если эта высота выше самой точки — она в тени. Поэтому тень ложится на пол,
 *      конвейеры, низкие постройки и стоящих юнитов, но блок не затеняет сам себя и более высокий сосед светел.
 *
 * Сетка карты привязана к миру (а не к экрану), а шаг её — степень двойки: при движении камеры каждый тексель
 * считается по тем же точкам мира, поэтому края теней не дрожат.
 *
 * Высоты условные, в мировых единицах (тайл = 8): стены рельефа выше защитных, деревья выше всех, конвейеры, трубы,
 * мосты и прочее «под пулями» — плоские. Летящее (пули, капсулы) тени здесь не отбрасывает; юниты — отдельно, в {@link UnitShadows}.
 */
final class Shadows{
    /** Над постройками, турелями и наземными юнитами, но под энергосетью, кронами и всем летающим. */
    static final float zCast = Layer.groundUnit + 1f;
    /** Высота, которая соответствует 1.0 в карте высот. */
    static final float maxHeight = 14f;
    /** Самый высокий заслон (дерево) — от него считается дальность развёртки и запас карты. */
    static final float tallest = 14f;
    /** Длина тени на единицу высоты при «обычной» длине. */
    static final float lengthPerHeight = 1.2f;
    /** Мягкость края тени (единицы высоты). */
    static final float softness = 2.2f;
    /** Текселей карты на единицу мира: не мельче пикселя спрайтов (4) и не крупнее тайла на 2 текселя. */
    static final float minTexels = 0.25f, maxTexels = 4f;
    /** Непрозрачность тени при силе ×1. */
    static final float baseAlpha = 0.4f;
    /** Запас вокруг экрана под крупные спрайты и многоклеточные блоки с центром за краем. */
    static final float pad = 40f;
    /** Меньше стольких пикселей экрана на тайл тени не различить — гаснут, чтобы не обходить всю карту. */
    static final float minTilePx = 4f, fullTilePx = 7f;
    /** С такой темноты ({@code tile.data}) движок заливает клетку чёрным целиком. */
    static final int black = 4;

    static FrameBuffer heights, spare;
    static ScreenQuad quad;
    static Shader sweepShader, mixShader;
    static boolean tried, broken;

    static final Rect view = new Rect();
    static final Mat oldProj = new Mat(), proj = new Mat();
    static final Color tmp = new Color();
    /** Высокое рисуется вторым проходом, поверх низкого: кроны и стволы турелей перекрывают соседей. */
    static final IntSeq tall = new IntSeq();

    static float strength, length;
    static final float diagonal = Mathf.sqrt2 / 2f;
    /** Направление К солнцу на карте (единичный вектор), множитель длины и яркости тени по солнцу. */
    static float sunX = diagonal, sunY = diagonal, sunLength = 1f, sunFade = 1f;
    /** Тени этого кадра считаются по солнцу кампании. */
    static boolean bySun;
    /** Полуденная тень не короче и не теряет направления: столько «наклона» от экватора остаётся всегда. */
    static final float noonTilt = 0.35f;
    static final Vec3 toSun = new Vec3();
    static int div;
    /** Для стенда: силуэтов (квадов) в карте высот за последний кадр. */
    static int casters;
    /** Последняя развёртка и её место в мире: тени юнитов не складываются с тенями построек. */
    static FrameBuffer result;
    static float resultX, resultY, resultW, resultH, resultAlpha, resultSoft;
    static long resultFrame = -10;
    /** Начало и высота копящейся полосы квадратов в строке; ключ 0 — полосы нет, {@link #space} — космос. */
    static int runStart;
    static float runKey;
    static final float space = -1f;

    private Shadows(){}

    static void init(){
        Events.run(Trigger.draw, Shadows::onDraw);
    }

    static void onDraw(){
        if(broken || !FxSettings.on() || Vars.state.isMenu() || Vars.renderer.pixelate || Vars.disableUI) return;
        strength = FxSettings.get(FxSettings.shadows) / 100f;
        if(strength <= 0.001f || Core.graphics.getWidth() < 8 || Core.graphics.getHeight() < 8) return;
        sun();
        //по солнцу тени гаснут с заходом; иначе в темноте тают вместе со светом
        if(bySun) strength *= sunFade;
        else if(Vars.state.rules.lighting) strength *= Mathf.clamp(1f - Vars.state.rules.ambientLight.a / 0.6f);
        Core.camera.bounds(view);
        float tilePx = Vars.tilesize * Core.graphics.getWidth() / Math.max(view.width, 1f);
        strength *= Mathf.clamp((tilePx - minTilePx) / (fullTilePx - minTilePx));
        if(strength <= 0.01f || !ready()) return;
        length = FxSettings.get(FxSettings.shadowLength) / 100f * lengthPerHeight * sunLength;
        div = FxSettings.get(FxSettings.quality) >= 1 ? 2 : 4;
        float z = Draw.z();
        Draw.draw(zCast, Shadows::render);
        Draw.z(z);
    }

    /**
     * Солнце над сектором кампании. Карта сектора — проекция поверхности на {@code Sector.rect} (right — восток, top —
     * север), поэтому проекции вектора на солнце на эти оси и есть направление на него по карте, а на нормаль сектора —
     * синус высоты. Тень: от солнца, длиной «горизонталь / высота» (котангенс), в пределах ×0.5…×2.2.
     */
    static void sun(){
        sunX = sunY = diagonal;
        sunLength = sunFade = 1f;
        bySun = false;
        Sector sector = Vars.state.getSector();
        if(sector == null || !Core.settings.getBool(FxSettings.shadowSun, true)) return;
        Planet planet = sector.planet;
        //где игра не меняет освещение, не меняем и тени; приливно захваченная планета (Эрекир) суток не имеет
        if(!planet.updateLighting || planet.tidalLock || sector.preset != null && sector.preset.noLighting) return;
        Vec3 up = sector.tile.v, right = sector.rect.right, top = sector.rect.top;
        float ul = up.len(), rl = right.len(), tl = top.len();
        if(ul < 0.001f || rl < 0.001f || tl < 0.001f) return;
        //солнце в системе самой планеты: поворот, обратный тому, что делает Sector.getLight
        toSun.set(planet.solarSystem.position).sub(planet.position).nor().rotate(Vec3.Y, planet.getRotation());
        float high = toSun.dot(up) / ul;
        //вектор тени по карте — от солнца; по «север—юг» — всегда прочь от экватора, чтобы в полдень не перескакивал
        float x = -toSun.dot(right) / rl, hemisphere = up.y >= 0f ? 1f : -1f;
        float y = hemisphere * Math.max(-toSun.dot(top) / tl * hemisphere, noonTilt);
        float len = Mathf.sqrt(x * x + y * y);
        sunX = -x / len;
        sunY = -y / len;
        sunLength = Mathf.clamp(len / Math.max(high, 0.42f), 0.5f, 2.2f);
        float f = Mathf.clamp((high + 0.05f) / 0.3f);
        sunFade = f * f * (3f - 2f * f);
        bySun = true;
    }

    static boolean ready(){
        if(!tried){
            tried = true;
            try{
                sweepShader = new Shader(Vars.tree.get("shaders/sfx-screen.vert"), Vars.tree.get("shaders/sfx-shadow.frag"));
                mixShader = new Shader(Vars.tree.get("shaders/sfx-screen.vert"), Vars.tree.get("shaders/sfx-shadowmix.frag"));
                quad = new ScreenQuad();
            }catch(Throwable t){
                Log.err("[VFX+] shadow shaders failed to compile, shadows disabled", t);
                broken = true;
            }
        }
        return !broken;
    }

    static void render(){
        try{
            cast();
        }catch(Throwable t){
            Log.err("[VFX+] shadows failed, disabled", t);
            broken = true;
        }
    }

    static void cast(){
        Core.camera.bounds(view);
        float tpu = texels(Core.graphics.getWidth() / view.width / div);
        float maxLen = tallest * length;
        //заслоны нужны только со стороны солнца: sideX/Y — длина самой длинной тени по осям, со знаком к солнцу
        float sideX = maxLen * sunX, sideY = maxLen * sunY;
        //размер — кусками по 128: при плавном зуме запас в пикселях меняется каждый кадр, а буфер пересоздавать незачем
        int bw = Mathf.clamp((Mathf.ceil((view.width + Math.abs(sideX) + pad * 2f) * tpu) + 127) / 128 * 128, 128, 4096);
        int bh = Mathf.clamp((Mathf.ceil((view.height + Math.abs(sideY) + pad * 2f) * tpu) + 127) / 128 * 128, 128, 4096);
        float rw = bw / tpu, rh = bh / tpu;
        //начало по сетке текселей: тексель всегда накрывает одни и те же точки мира
        float x0 = Mathf.floor((view.x - pad + Math.min(sideX, 0f)) * tpu) / tpu;
        float y0 = Mathf.floor((view.y - pad + Math.min(sideY, 0f)) * tpu) / tpu;

        heights = fit(heights, bw, bh);
        spare = fit(spare, bw, bh);

        Draw.flush();
        oldProj.set(Draw.proj());
        heights.begin(Color.clear);
        Draw.proj(proj.setOrtho(x0, y0, rw, rh));
        try{
            silhouettes(x0, y0, rw, rh);
        }finally{
            Draw.flush();
            Draw.mixcol();
            Draw.color();
            Draw.proj(oldProj);
            heights.end();
        }
        if(casters == 0) return;

        result = sweep(bw, bh, maxLen * tpu, 1f / tpu / length / maxHeight);
        resultX = x0;
        resultY = y0;
        resultW = rw;
        resultH = rh;
        resultAlpha = Math.min(baseAlpha * strength, 0.85f);
        resultSoft = Math.min(softness, softness * lengthPerHeight / length) / maxHeight;
        resultFrame = Core.graphics.getFrameId();

        //сложение поверх того, что уже нарисовано (сцена PostFx или экран)
        Gl.enable(Gl.blend);
        Blending.normal.apply();
        result.getTexture().setFilter(TextureFilter.linear);
        result.getTexture().bind(0);
        mixShader.bind();
        mixShader.setUniformi("u_sweep", 0);
        mixShader.setUniformf("u_origin", (view.x - x0) / rw, (view.y - y0) / rh);
        mixShader.setUniformf("u_scale", view.width / rw, view.height / rh);
        //поперёк луча — там, где у края тени «пила»
        mixShader.setUniformf("u_tap", -sunY * 0.35f / bw, sunX * 0.35f / bh);
        //край размыт на одну и ту же ширину в мире: у длинных теней он не расплывается в полосу
        mixShader.setUniformf("u_soft", resultSoft);
        mixShader.setUniformf("u_alpha", resultAlpha);
        quad.render(mixShader);
    }

    /**
     * Развёртка к солнцу: проходы с шагом 1, 4, 16, 64 по очереди из одного буфера в другой, в каждом — сама точка и
     * три выборки дальше; после прохода с шагом n учтены все шаги от 0 до 4n − 1. Шаг — один тексель по старшей оси луча
     * (по диагонали — ровно (1, 1)), по младшей дробный: под косым углом линейная фильтрация даёт ровный край, и при
     * повороте солнца он плывёт без щелчков.
     * @param reach длина самой длинной тени в текселях
     * @param drop на сколько (в долях maxHeight) луч поднимается за тексель пути
     */
    static FrameBuffer sweep(int bw, int bh, float reach, float drop){
        FrameBuffer from = heights, to = spare;
        Gl.disable(Gl.blend);
        sweepShader.bind();
        sweepShader.setUniformi("u_height", 0);
        float major = Math.max(Math.abs(sunX), Math.abs(sunY));
        float ex = sunX / major, ey = sunY / major;
        int far = Mathf.ceil(reach * major);
        //без солнца кампании выборки ровно в центрах текселей: смешивать нечего
        TextureFilter filter = bySun ? TextureFilter.linear : TextureFilter.nearest;
        for(int step = 1; step <= far; step *= 4){
            to.begin(Color.clear);
            from.getTexture().setFilter(filter);
            from.getTexture().bind(0);
            for(int j = 1; j <= 3; j++){
                float ox = ex * j * step, oy = ey * j * step;
                sweepShader.setUniformf(sweepNames[j - 1], ox / bw, oy / bh, (ox * sunX + oy * sunY) * drop);
            }
            quad.render(sweepShader);
            to.end();
            FrameBuffer next = from;
            from = to;
            to = next;
        }
        return from;
    }

    static final String[] sweepNames = {"u_a", "u_b", "u_c"};

    /** Шаг сетки — ближайшая степень двойки к желаемой: при плавном зуме сетка не «плывёт», а меняется изредка. */
    static float texels(float want){
        float t = minTexels;
        while(t < maxTexels && t * Mathf.sqrt2 < want) t *= 2f;
        return t;
    }

    static FrameBuffer fit(FrameBuffer b, int w, int h){
        if(b == null){
            b = new FrameBuffer(w, h);
        }else if(b.getWidth() != w || b.getHeight() != h){
            b.resize(w, h);
        }
        return b;
    }

    static void silhouettes(float x0, float y0, float rw, float rh){
        casters = 0;
        tall.clear();
        int ts = Vars.tilesize;
        int tx0 = Math.max(Mathf.floor(x0 / ts), 0), ty0 = Math.max(Mathf.floor(y0 / ts), 0);
        int tx1 = Math.min(Mathf.ceil((x0 + rw) / ts), Vars.world.width() - 1);
        int ty1 = Math.min(Mathf.ceil((y0 + rh) / ts), Vars.world.height() - 1);
        Team team = Vars.player == null ? null : Vars.player.team();

        for(int y = ty0; y <= ty1; y++){
            runKey = 0f;
            for(int x = tx0; x <= tx1; x++){
                Tile tile = Vars.world.tile(x, y);
                if(tile == null){
                    run(x, y, 0f);
                    continue;
                }
                Block block = tile.block();
                if(block.isAir()){
                    //пустота (космос): тени на неё не ложатся — метка в G
                    run(x, y, tile.floor() instanceof EmptyFloor ? space : 0f);
                    continue;
                }
                Building build = tile.build;
                if(build != null){
                    if(build.tile != tile || team != null && !build.wasVisible && build.inFogTo(team)){
                        run(x, y, 0f);
                        continue;
                    }
                }else if(tile.data >= black && tile.isDarkened()){
                    //глубина скалы залита чёрным: тени там не видно, а наружу она оттуда не достаёт
                    run(x, y, 0f);
                    continue;
                }
                float h = height(block, build);
                if(h <= 0f){
                    run(x, y, 0f);
                    continue;
                }
                //сплошные квадраты одной высоты (рельеф, малые стены) — одной полосой на строку: скал на дальнем зуме тысячи
                boolean square = block.size == 1 && (build == null
                    ? !(block instanceof Prop || block instanceof TallBlock || block instanceof TreeBlock)
                    : block instanceof Wall);
                if(square){
                    run(x, y, h);
                    continue;
                }
                run(x, y, 0f);
                casters++;
                if(block instanceof Turret){
                    Turret turret = (Turret)block;
                    if(turret.drawer instanceof DrawTurret){
                        //основание — низкое, ствол — отдельно, вторым проходом, с поворотом
                        TextureRegion base = ((DrawTurret)turret.drawer).base;
                        level(3f);
                        if(base != null && base.found()) Draw.rect(base, build.x, build.y);
                        else Fill.square(build.x, build.y, block.size * ts / 2f);
                        tall.add(tile.pos());
                        continue;
                    }
                }
                if(block instanceof TreeBlock || block instanceof TallBlock){
                    tall.add(tile.pos());
                    continue;
                }
                level(h);
                shape(tile, block, build);
            }
            run(tx1 + 1, y, 0f);
        }

        for(int i = 0; i < tall.size; i++){
            Tile tile = Vars.world.tile(tall.items[i]);
            if(tile == null) continue;
            Block block = tile.block();
            level(height(block, tile.build));
            if(block instanceof Turret && tile.build instanceof Turret.TurretBuild){
                Draw.rect(block.region, tile.build.x, tile.build.y, ((Turret.TurretBuild)tile.build).rotation - 90f);
            }else{
                shape(tile, block, tile.build);
            }
        }
    }

    /** Клетка (x, y) с ключом key: пока ключ тот же, полоса растёт; сменился — прежняя рисуется одним прямоугольником. */
    static void run(int x, int y, float key){
        if(key == runKey) return;
        if(runKey != 0f){
            float ts = Vars.tilesize;
            if(runKey == space){
                Draw.color(Color.white);
                Draw.mixcol(tmp.set(0f, 1f, 0f, 1f), 1f);
            }else{
                level(runKey);
            }
            Fill.crect((runStart - 0.5f) * ts, (y - 0.5f) * ts, (x - runStart) * ts, ts);
            casters++;
        }
        runStart = x;
        runKey = key;
    }

    /** Следующие спрайты лягут в карту высот сплошным цветом высоты h (форма — по альфе картинки). */
    static void level(float h){
        //R копит развёртка, B остаётся своей высотой
        float v = Mathf.clamp(h / maxHeight);
        Draw.color(Color.white);
        Draw.mixcol(tmp.set(v, 0f, v, 1f), 1f);
    }

    static void shape(Tile tile, Block block, Building build){
        float x = tile.drawx(), y = tile.drawy(), half = block.size * Vars.tilesize / 2f;
        if(build == null){
            //рельеф
            if(block instanceof Prop){
                //те же варианты и положение, что у ванильного drawBase
                TextureRegion r = block.variants > 0 ? block.variantRegions[Mathf.randomSeed(tile.pos(), 0, Math.max(0, block.variantRegions.length - 1))] : block.region;
                Draw.rect(r, x, y);
            }else if(block instanceof TallBlock || block instanceof TreeBlock){
                TextureRegion r = block.variants > 0 ? block.variantRegions[Mathf.randomSeed(tile.pos(), 0, Math.max(0, block.variantRegions.length - 1))] : block.region;
                float rot = block instanceof TallBlock ? Mathf.randomSeedRange(tile.pos() + 1, ((TallBlock)block).rotationRand) : Mathf.randomSeed(tile.pos(), 0, 4) * 90f;
                Draw.rect(r, x, y, rot);
            }else{
                //крупные блоки окружения без здания
                Fill.square(x, y, half);
            }
            return;
        }
        if(block instanceof Wall || !block.fullIcon.found()){
            //стены и так квадратные; у дверей и крупных стен варианты картинки нам не важны
            Fill.square(x, y, half);
        }else{
            Draw.rect(block.fullIcon, x, y, block.rotate && block.rotateDraw ? build.rotdeg() : 0f);
        }
    }

    /** Условная высота блока; 0 — тени не даёт. */
    static float height(Block block, Building build){
        //стройка и разборка — ещё голограмма, тени нет
        if(block.isAir() || block instanceof SeaBush || block instanceof Seaweed || block instanceof ConstructBlock) return 0f;
        if(block instanceof TreeBlock) return tallest;
        if(block instanceof TallBlock) return 11f;
        if(block instanceof StaticTree) return 10f;
        if(block instanceof StaticWall) return 8f;
        if(block instanceof Cliff) return 5f;
        if(block instanceof Prop) return 3f;
        //конвейеры, трубы, мосты, маршрутизаторы — плоские
        if(block.underBullets || !block.solid && !(block instanceof Door)) return 0f;
        if(build != null && block instanceof Door && !build.checkSolid()) return 0f;
        if(block instanceof Turret) return 5f + block.size;
        if(block instanceof CoreBlock) return Math.min(7f + block.size, 13f);
        if(block instanceof Wall) return 6f;
        //окружение без своего класса (кристаллы, столбы) и всё остальное: крупнее — выше
        return Math.min(3f + block.size * 1.6f, 12f);
    }
}
