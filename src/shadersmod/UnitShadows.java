package shadersmod;

import arc.Core;
import arc.Events;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.Gl;
import arc.graphics.Texture.TextureFilter;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.ScreenQuad;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.FrameBuffer;
import arc.graphics.gl.Shader;
import arc.math.Mat;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.struct.FloatSeq;
import arc.struct.IntFloatMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import mindustry.Vars;
import mindustry.entities.Leg;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.Team;
import mindustry.gen.BlockUnitc;
import mindustry.gen.Drawc;
import mindustry.gen.Groups;
import mindustry.gen.Legsc;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.graphics.Layer;
import mindustry.type.UnitType;

/**
 * Тени юнитов (0.9.0). Ванильные — сдвинутый вниз-влево силуэт у летающих и круглое пятно у наземных — подменяются
 * своими: тень падает от того же солнца, что и у построек ({@link Shadows#sun}), повторяет форму юнита и имеет мягкий край.
 *
 * Как: все силуэты кадра рисуются белым в общий буфер-маску (пересекающиеся тени сливаются, а не чернеют вдвое), и маска
 * одним проходом кладётся на мир с размытием (sfx-unitshadow.frag). Два прохода: наземные — под юнитами, летающие — там
 * же, где ванильные, поверх всего наземного. В тени постройки тень юнита не складывается с ней: там прямого света нет.
 *
 * Ванильная отрисовка отключается без патчей: у типа юнита регион тени подменяется пустым, у летающих и низко сидящих
 * снимается флаг круглого пятна; при «выкл», F2 и пикселизации всё возвращается как было.
 */
final class UnitShadows{
    /** Под наземными юнитами, но над постройками и турелями. */
    static final float zGround = Layer.groundUnit - 1.5f;
    /** Там же, где тени авиации в игре, — чуть раньше темноты карты, чтобы она накрывала и их. */
    static final float zAir = Layer.darkness - 0.01f;
    /** Непрозрачность при силе ×1 (у игры тень авиации — 0.22). */
    static final float groundAlpha = 0.38f, airAlpha = 0.32f;
    /** Радиус размытия края в мировых единицах: у летящего тень дальше от заслона — мягче. */
    static final float groundBlur = 0.8f, airBlur = 1.7f;
    /** Сдвиг тени летящего при высоте 1 — как у игры (-12, -13). */
    static final float flyShift = Mathf.len(UnitType.shadowTX, UnitType.shadowTY);
    /** С такой ванильной «высоты тени» юнит стоит на ногах над землёй: отдельные тени ног и тело на весу. */
    static final float raisedElevation = 0.15f;
    /** Пятно под самим юнитом: есть и ночью, когда солнечная тень пропадает. */
    static final float contact = 0.7f;
    /** Запас маски вокруг экрана под размытие. */
    static final float pad = 8f;

    static FrameBuffer mask;
    static ScreenQuad quad;
    static Shader shader;
    static boolean tried, broken, suppressed;

    /** Что было у типов до подмены. */
    static final ObjectMap<UnitType, TextureRegion> regions = new ObjectMap<>();
    static final ObjectMap<UnitType, Boolean> blobs = new ObjectMap<>();
    static TextureRegion empty;

    static final Seq<Unit> ground = new Seq<>(false), air = new Seq<>(false);
    static final FloatSeq groundAlphas = new FloatSeq(), airAlphas = new FloatSeq();
    /** Плавное исчезновение тени над космосом (по id юнита). */
    static final IntFloatMap floorFade = new IntFloatMap();

    static final Rect view = new Rect();
    static final Mat oldProj = new Mat(), proj = new Mat();
    static final Vec2 attach = new Vec2(), knee = new Vec2();

    static float strength, dirX, dirY, length, daylight;
    static int div;
    static Team team;
    /** Для стенда: силуэтов за кадр. */
    static int drawn;

    private UnitShadows(){}

    static void init(){
        Fork.find();
        Events.run(Trigger.draw, UnitShadows::onDraw);
        Events.on(WorldLoadEvent.class, e -> floorFade.clear());
    }

    static void onDraw(){
        if(broken) return;
        strength = FxSettings.get(FxSettings.unitShadows) / 100f;
        boolean want = strength > 0.001f && FxSettings.on() && !Vars.renderer.pixelate && ready();
        suppress(want);
        if(!want || Vars.state.isMenu() || Core.graphics.getWidth() < 8 || Core.graphics.getHeight() < 8 || Fork.hidden()) return;

        Shadows.sun();
        dirX = -Shadows.sunX;
        dirY = -Shadows.sunY;
        length = Mathf.clamp(FxSettings.get(FxSettings.shadowLength) / 100f * Shadows.sunLength, 0.35f, 2.5f);
        daylight = Shadows.bySun ? Shadows.sunFade
            : Vars.state.rules.lighting ? Mathf.clamp(1f - Vars.state.rules.ambientLight.a / 0.6f) : 1f;
        div = FxSettings.get(FxSettings.quality) >= 1 ? 2 : 4;
        team = Vars.player == null ? null : Vars.player.team();
        if(floorFade.size > 4096) floorFade.clear();

        Core.camera.bounds(view);
        ground.clear();
        air.clear();
        groundAlphas.clear();
        airAlphas.clear();
        drawn = 0;
        //не Groups.unit: клиенты и моды прячут юнитов, убирая их из списка отрисовки
        for(int i = 0; i < Groups.draw.size(); i++){
            Drawc d = Groups.draw.index(i);
            if(d instanceof Unit u) consider(u);
        }

        float z = Draw.z();
        if(!ground.isEmpty()) Draw.draw(zGround, UnitShadows::renderGround);
        if(!air.isEmpty()) Draw.draw(zAir, UnitShadows::renderAir);
        Draw.z(z);
    }

    static boolean ready(){
        if(!tried){
            tried = true;
            try{
                shader = new Shader(Vars.tree.get("shaders/sfx-screen.vert"), Vars.tree.get("shaders/sfx-unitshadow.frag"));
                quad = new ScreenQuad();
            }catch(Throwable t){
                Log.err("[VFX+] unit shadow shader failed to compile, vanilla unit shadows stay", t);
                broken = true;
            }
        }
        return !broken;
    }

    /** Отключить (или вернуть) ванильные тени юнитов. Каждый кадр: типы могут переподгрузиться. */
    static void suppress(boolean on){
        if(!on && !suppressed) return;
        if(empty == null){
            empty = new TextureRegion(Core.atlas.white());
            empty.width = 0;
            empty.height = 0;
        }
        Seq<UnitType> types = Vars.content.units();
        for(int i = 0; i < types.size; i++){
            UnitType type = types.get(i);
            if(on){
                if(type.shadowRegion != empty){
                    if(type.shadowRegion == null) continue;
                    regions.put(type, type.shadowRegion);
                    type.shadowRegion = empty;
                }
                //круглое пятно — та же тень, только ничем не отброшенная; у стоящих на высоких ногах оставляем:
                //оно затеняет ноги под телом
                if(type.drawSoftShadow && (type.flying || type.shadowElevation <= raisedElevation)){
                    blobs.put(type, true);
                    type.drawSoftShadow = false;
                }
            }else{
                TextureRegion was = regions.get(type);
                if(was != null && type.shadowRegion == empty) type.shadowRegion = was;
                if(blobs.containsKey(type)) type.drawSoftShadow = true;
            }
        }
        if(!on){
            regions.clear();
            blobs.clear();
        }
        suppressed = on;
    }

    static void consider(Unit u){
        UnitType type = u.type;
        if(u instanceof BlockUnitc || !u.isAdded() || team != null && u.inFogTo(team)) return;
        float alpha = Fork.alpha(u);
        if(alpha <= 0.01f) return;
        float reach = type.hitSize * 2f + shift(u) + 24f;
        if(u.x + reach < view.x || u.x - reach > view.x + view.width || u.y + reach < view.y || u.y - reach > view.y + view.height) return;
        if(u.elevation > 0.5f || type.flying && u.dead){
            air.add(u);
            airAlphas.add(alpha);
        }else{
            ground.add(u);
            groundAlphas.add(alpha);
        }
    }

    /** Насколько далеко от юнита лежит его тень. */
    static float shift(Unit u){
        UnitType type = u.type;
        float h;
        if(type.flying){
            h = flyShift * Mathf.clamp(u.elevation, Math.min(type.shadowElevation, 1f), 1f) * type.shadowElevationScl;
        }else{
            //«рост» наземного: мелким тень короткая, гигантам длинная; на ногах — как у игры по их высоте
            float stand = Mathf.clamp(type.hitSize * 0.25f, 2f, 7f);
            stand = Math.max(stand, flyShift * type.shadowElevation * type.shadowElevationScl);
            h = Math.max(stand, flyShift * Mathf.clamp(u.elevation) * type.shadowElevationScl);
        }
        return h * length * (1f - u.drownTime);
    }

    static void renderGround(){
        render(ground, groundAlphas, false);
    }

    static void renderAir(){
        render(air, airAlphas, true);
    }

    static void render(Seq<Unit> units, FloatSeq alphas, boolean flying){
        if(broken) return;
        try{
            Core.camera.bounds(view);
            float tpu = Shadows.texels(Core.graphics.getWidth() / view.width / div);
            float blur = flying ? airBlur : groundBlur;
            int bw = Mathf.clamp((Mathf.ceil((view.width + pad * 2f) * tpu) + 127) / 128 * 128, 128, 4096);
            int bh = Mathf.clamp((Mathf.ceil((view.height + pad * 2f) * tpu) + 127) / 128 * 128, 128, 4096);
            float rw = bw / tpu, rh = bh / tpu;
            //по сетке текселей, чтобы край не «кипел» при движении камеры
            float x0 = Mathf.floor((view.x - pad) * tpu) / tpu, y0 = Mathf.floor((view.y - pad) * tpu) / tpu;
            mask = Shadows.fit(mask, bw, bh);

            Draw.flush();
            oldProj.set(Draw.proj());
            mask.begin(Color.clear);
            Draw.proj(proj.setOrtho(x0, y0, rw, rh));
            try{
                Draw.mixcol(Color.white, 1f);
                for(int i = 0; i < units.size; i++){
                    silhouette(units.get(i), alphas.get(i), flying);
                }
            }finally{
                Draw.flush();
                Draw.mixcol();
                Draw.color();
                Lines.stroke(1f);
                Draw.proj(oldProj);
                mask.end();
            }
            composite(x0, y0, rw, rh, blur, flying);
        }catch(Throwable t){
            Log.err("[VFX+] unit shadows failed, disabled", t);
            broken = true;
            suppress(false);
        }
    }

    static void silhouette(Unit u, float alpha, boolean flying){
        UnitType type = u.type;
        TextureRegion region = regions.get(type);
        if(region == null || !region.found()) return;
        float off = shift(u), dx = dirX * off, dy = dirY * off;

        //над космосом тени лежать не на чем
        float dest = Vars.world.floorWorld(u.x + dx, u.y + dy).canShadow ? 1f : 0f;
        float fade = Mathf.approachDelta(floorFade.get(u.id, dest), dest, 0.11f);
        floorFade.put(u.id, fade);
        alpha *= fade * (1f - u.drownTime);
        if(alpha <= 0.01f) return;

        float rot = u.rotation - 90f;
        drawn++;
        if(flying){
            //ночью тень авиации не исчезает совсем: по ней видно, где летящий
            Draw.color(Color.white, alpha * Mathf.lerp(0.35f, 1f, daylight));
            Draw.rect(region, u.x + dx, u.y + dy, rot);
            return;
        }
        boolean raised = !type.flying && type.shadowElevation > raisedElevation;
        if(!raised){
            Draw.color(Color.white, alpha * contact);
            Draw.rect(region, u.x, u.y, rot);
        }
        if(daylight <= 0.01f) return;
        Draw.color(Color.white, alpha * daylight);
        if(raised){
            if(u instanceof Legsc legs) legs(u, legs, dx, dy);
        }else{
            //промежуточная копия — тень «вытянута» от подошвы, а не висит отдельно
            Draw.rect(region, u.x + dx * 0.5f, u.y + dy * 0.5f, rot);
        }
        Draw.rect(region, u.x + dx, u.y + dy, rot);
    }

    /** Тени ног: ступня на земле, колено и крепление к телу — на весу. Геометрия — как в UnitType.drawLegs. */
    static void legs(Unit u, Legsc unit, float dx, float dy){
        UnitType type = u.type;
        Leg[] legs = unit.legs();
        if(legs == null || !type.legRegion.found()) return;
        for(int i = 0; i < legs.length; i++){
            Leg leg = legs[i];
            int flips = Mathf.sign(i >= legs.length / 2f);
            unit.legOffset(attach, i).add(u);
            knee.set(leg.base).sub(leg.joint).inv().setLength(type.legExtension);
            float lift = leg.moving ? Mathf.slope(1f - leg.stage) * 0.5f : 0f;
            float fx = leg.base.x + dx * lift, fy = leg.base.y + dy * lift;
            float jx = leg.joint.x + dx * 1.15f, jy = leg.joint.y + dy * 1.15f;

            Lines.stroke(type.legRegion.height * type.legRegion.scl() * flips);
            Lines.line(type.legRegion, attach.x + dx, attach.y + dy, jx, jy, false);
            if(type.legBaseRegion.found()){
                Lines.stroke(type.legBaseRegion.height * type.legRegion.scl() * flips);
                Lines.line(type.legBaseRegion, jx + knee.x, jy + knee.y, fx, fy, false);
            }
            if(type.jointRegion.found()) Draw.rect(type.jointRegion, jx, jy);
            if(type.footRegion.found()) Draw.rect(type.footRegion, fx, fy, attach.angleTo(leg.base));
        }
        if(type.baseRegion.found()) Draw.rect(type.baseRegion, u.x + dx, u.y + dy, unit.baseRotation() - 90f);
    }

    static void composite(float x0, float y0, float rw, float rh, float blur, boolean flying){
        float alpha = Mathf.clamp((flying ? airAlpha : groundAlpha) * strength, 0f, 0.7f);
        //в тени постройки остаётся только разница: вместе выходит не темнее самой тёмной из двух
        boolean shade = Shadows.result != null && Core.graphics.getFrameId() - Shadows.resultFrame <= 2;

        Gl.enable(Gl.blend);
        Blending.normal.apply();
        if(shade){
            Shadows.result.getTexture().bind(1);
        }
        mask.getTexture().setFilter(TextureFilter.linear);
        mask.getTexture().bind(0);
        shader.bind();
        shader.setUniformi("u_mask", 0);
        shader.setUniformi("u_shade", shade ? 1 : 0);
        shader.setUniformf("u_origin", (view.x - x0) / rw, (view.y - y0) / rh);
        shader.setUniformf("u_scale", view.width / rw, view.height / rh);
        shader.setUniformf("u_blur", blur / rw, blur / rh);
        shader.setUniformf("u_alpha", alpha);
        if(shade){
            float buildings = Shadows.resultAlpha;
            shader.setUniformf("u_shaded", Math.max(alpha - buildings, 0f) / (1f - buildings));
            shader.setUniformf("u_shadeOrigin", (view.x - Shadows.resultX) / Shadows.resultW, (view.y - Shadows.resultY) / Shadows.resultH);
            shader.setUniformf("u_shadeScale", view.width / Shadows.resultW, view.height / Shadows.resultH);
            shader.setUniformf("u_soft", Shadows.resultSoft);
        }else{
            //без теней построек sampler u_shade смотрит в ту же маску, но ничего не меняет
            shader.setUniformf("u_shaded", alpha);
            shader.setUniformf("u_shadeOrigin", 0f, 0f);
            shader.setUniformf("u_shadeScale", 1f, 1f);
            shader.setUniformf("u_soft", 1f);
        }
        quad.render(shader);
    }

    /** То, что есть только в клиентах-форках (Foo's, Monolith): прячущие и полупрозрачные юниты. В ванили всё пусто. */
    static final class Fork{
        static java.lang.reflect.Field hidingUnits, hidingAir, circles, formation, typeAlpha, assisting;
        static java.lang.reflect.Method fadeLocal;

        static void find(){
            hidingUnits = field("mindustry.client.ClientVars", "hidingUnits");
            hidingAir = field("mindustry.client.ClientVars", "hidingAirUnits");
            circles = field("agzam4.gameutils.UnitsVisibility", "hide");
            formation = field("mindustry.type.UnitType", "formationAlpha");
            typeAlpha = field("mindustry.type.UnitType", "typeAlpha");
            assisting = field("mindustry.gen.Player", "assisting");
            try{
                fadeLocal = Class.forName("sonkaextras.fd.SmartTransparency", true, Vars.class.getClassLoader())
                    .getMethod("fadeLocalUnit", boolean.class, boolean.class);
            }catch(Throwable ignored){
            }
        }

        static java.lang.reflect.Field field(String type, String name){
            try{
                java.lang.reflect.Field f = Class.forName(type, true, Vars.class.getClassLoader()).getDeclaredField(name);
                f.setAccessible(true);
                return f;
            }catch(Throwable ignored){
                return null;
            }
        }

        static boolean flag(java.lang.reflect.Field f, Object on){
            try{
                return f != null && f.getBoolean(on);
            }catch(Throwable ignored){
                return false;
            }
        }

        static float number(java.lang.reflect.Field f, Object on){
            try{
                if(f == null) return 1f;
                float v = f.getFloat(on);
                return v < 0f ? 1f : v;
            }catch(Throwable ignored){
                return 1f;
            }
        }

        /** Юниты скрыты целиком (кружками). */
        static boolean hidden(){
            return flag(circles, null);
        }

        /** Прозрачность, с которой клиент рисует этого юнита (0 — не рисует). */
        static float alpha(Unit u){
            if(flag(hidingUnits, null) || u.isFlying() && flag(hidingAir, null)) return 0f;
            if(u.controller() instanceof Player p && !u.type.isModded()){
                if(!p.isLocal() && flag(assisting, p)) return number(formation, null);
                try{
                    if(fadeLocal != null && (Boolean)fadeLocal.invoke(null, p.isLocal(), false)) return number(formation, null);
                }catch(Throwable ignored){
                }
            }
            return number(typeAlpha, u.type);
        }
    }
}
