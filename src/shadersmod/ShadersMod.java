package shadersmod;

import arc.Core;
import arc.Events;
import arc.input.KeyBind;
import arc.input.KeyCode;
import arc.util.Log;
import mindustry.Vars;
import mindustry.game.EventType.ClientLoadEvent;
import mindustry.game.EventType.Trigger;
import mindustry.mod.Mod;

/**
 * Мод «шейдеры»: чисто клиентская пост-обработка мира (hidden в mod.hjson — на совместимость с серверами не влияет).
 * Этап 1: свой bloom, лучи-звёзды, цветокор, виньетка, пресеты, хоткей сравнения «до/после».
 * Этап 2: разрушение юнитов и построек на куски спрайта (Shards), отражения в жидкостях (Reflections).
 * Этап 3: следы и свечение двигателей авиации (Engines), ресурсы из разрушенных построек (Props), ванильные гильзы
 *         всем турелям на патронах цветом снаряда (CasingFx), частицы стройки цвета пола и дым повреждённых юнитов (Puffs).
 * Этап 4: свечение тория и кинетического сплава (Glow), особые смерти по добившему снаряду (DeathFx),
 *         стекание жидкостей с юнитов по дебаффу (Drips), атмосферная погода (Atmos); гильзы — без огнемётов, сила от турели.
 * Дым пожаров (FireSmoke): свой у каждого горючего, гуще с его количеством.
 * Производство (Industry): плавильни (SmelterFx) — свет огня, марево, искры при выдаче; буры (DrillFx) —
 *         насыпь и крошка цвета руды, искры в точках реза, удары ударных, луч плазменных; дробилки — пыль у стены.
 *         Заводы и нагреватели (PlantFx), генераторы (PowerFx), нефтяная вышка и гидронасос (PumpFx, Stains — лужи).
 * Взрывы реакторов (Blasts): свой у каждого, ударная волна искажает картинку.
 * Следы гусениц танков (Treads): отпечатки протектора под каждой гусеницей, цвет и глубина — от пола.
 * Тени юнитов (UnitShadows): от того же солнца, по форме юнита, мягкие; у пауков — с ногами.
 * Свет (Lights): тени от источников света в темноте, вспышки с тенями, подсветка граней.
 */
public class ShadersMod extends Mod{
    /** F2 — в ванили и в клиенте Monolith свободна. Переназначается в «Настройки → Управление». */
    static KeyBind toggleKey;

    public ShadersMod(){
        //на выделенном сервере рисовать нечего
        if(Vars.headless) return;

        //бинд создаём сразу: KeyBind при создании подхватывает сохранённое переназначение из настроек,
        //а окно «Управление» должно увидеть его до первого открытия
        toggleKey = KeyBind.add("sfx-toggle", KeyCode.f2, "vfx_plus");

        Events.on(ClientLoadEvent.class, e -> {
            try{
                FxSettings.migrate();
                FxSettings.build();
            }catch(Throwable t){
                Log.err("[VFX+] settings UI failed", t);
            }
            PostFx.init();
            Shards.init();
            Reflections.init();
            Props.init();
            Puffs.init();
            Engines.init();
            //DeathFx после Shards: он теперь сам ловит гибель юнитов и вызывает Shards.onUnit
            init("glow", Glow::init);
            init("deaths", DeathFx::init);
            init("drips", Drips::init);
            init("treads", Treads::init);
            init("weather", Atmos::init);
            init("sky", Sky::init);
            init("reactors", ReactorFx::init);
            //взрывы — до света: его сбор вспышек спрашивает у них же
            init("blasts", Blasts::init);
            //щиты — после взрывов: их волна пробоя идёт в тот же список, который взрывы очищают каждый кадр
            init("shields", ShieldFx::init);
            init("fire-smoke", FireSmoke::init);
            init("grit", Grit::init);
            init("industry", Industry::init);
            init("nodes", NodeFx::init);
            init("assemble", AssembleFx::init);
            init("launch", LaunchFx::init);
            init("lobs", Lobs::init);
            init("shadows", Shadows::init);
            init("unit-shadows", UnitShadows::init);
            init("lights", Lights::init);
            try{
                Log.info("[VFX+] casings on @ turrets", CasingFx.install());
                Log.info("[VFX+] casing force: @", CasingFx.forceLog);
            }catch(Throwable t){
                Log.err("[VFX+] casings install failed", t);
            }
            //волны — после всего контента (оборачивают эффекты полов и пуль, как гильзы)
            init("waves", Waves::init);
            Events.run(Trigger.update, ShadersMod::update);
        });
    }

    /** Новые части — каждая отдельно: падение одной не должно уносить остальные. */
    static void init(String name, Runnable r){
        try{
            r.run();
        }catch(Throwable t){
            Log.err("[VFX+] " + name + " init failed", t);
        }
    }

    static void update(){
        //не перехватывать F2, пока игрок печатает в чат/поле ввода
        if(Core.scene.hasField() || !Core.input.keyTap(toggleKey)) return;

        boolean now = !FxSettings.on();
        Core.settings.put(FxSettings.enabled, now);
        Vars.ui.showInfoToast(Core.bundle.get(now ? "sfx.toast.on" : "sfx.toast.off"), 1.2f);
    }
}
