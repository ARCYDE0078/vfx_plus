package shadersmod;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import arc.math.geom.Rect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.Trigger;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.world.blocks.power.NuclearReactor;
import mindustry.world.blocks.power.VariableReactor;

/**
 * Дым перегретых реакторов.
 *
 * Ториевый реактор (и всё, что от NuclearReactor, — модовые тоже): по его heat 0…1. Ваниль пускает редкие серые
 * клочки с heat 0.3 (smokeThreshold); здесь — столб дыма, который поднимается В ВЫСОТУ (Sky: перспектива от камеры,
 * столб в стороне от центра экрана виден наклонённым, при движении камеры «качается» — чувствуется объём).
 * С ростом жара дым гуще, темнее, выше и шире: сначала светлый пар, к критике — чёрная копоть клубами.
 * Дальше — оранжевый накал корпуса (и свет ночью), угольки из щелей, у самой критики — искры и выбросы клубов.
 * Эрекирский реактор (VariableReactor): то же по instability — он тоже взрывается, когда она доходит до 1.
 * Ударный реактор не перегревается (его взрыв зависит только от разгона) — его не трогаем.
 *
 * Обход — только построек в кадре (buildingTree команд, как у Glow); рамка с запасом: дым уходит вверх и вбок.
 */
final class ReactorFx{
    static final float zHeat = Layer.blockAdditive + 0.25f;
    static final Rand rand = new Rand();
    static final Rect view = new Rect();
    static final Color light = new Color();
    static final Cons<Building> visit = ReactorFx::visit;
    static float amount, dt, time;

    private ReactorFx(){}

    static void init(){
        Events.run(Trigger.draw, () -> {
            try{
                draw();
            }catch(Throwable t){
                arc.util.Log.err("[VFX+] reactor fx", t);
                amount = 0f;
            }
        });
    }

    static void draw(){
        amount = Puffs.amount(FxSettings.reactors);
        if(amount <= 0f || Vars.state.isMenu()) return;
        dt = Vars.state.isPaused() ? 0f : Time.delta;
        time = Time.time;
        float z = Draw.z();
        Core.camera.bounds(view);
        view.grow(96f);
        for(TeamData data : Vars.state.teams.present){
            if(data.buildingTree != null) data.buildingTree.intersect(view, visit);
        }
        Draw.reset();
        Draw.z(z);
    }

    static void visit(Building b){
        if(b instanceof NuclearReactor.NuclearReactorBuild nb){
            NuclearReactor r = (NuclearReactor)b.block;
            //начинаем чуть раньше ванили (лёгкий пар), к её порогу уже заметный дым
            float t0 = r.smokeThreshold * 0.75f;
            if(nb.heat <= t0) return;
            if(b.inFogTo(Vars.player.team())) return;
            emit(b, Mathf.clamp((nb.heat - t0) / (1f - t0)), false);
        }else if(b instanceof VariableReactor.VariableReactorBuild vb){
            float t0 = 0.08f;
            if(vb.instability <= t0) return;
            if(b.inFogTo(Vars.player.team())) return;
            emit(b, Mathf.clamp((vb.instability - t0) / (1f - t0)), true);
        }
    }

    /** sev 0…1 — насколько близко к взрыву. flux — эрекирский: дым с тёплым оттенком, угольки цвета его пара. */
    static void emit(Building b, float sev, boolean flux){
        float size = b.block.size * Vars.tilesize;
        float half = size / 2f;
        float sizeScl = b.block.size / 3f;
        drawHeat(b, sev, size, flux);
        if(dt <= 0f) return;

        //столб: чем горячее, тем чаще, крупнее, темнее и выше. Отдельные клубы должны читаться — сплошная
        //непрозрачная масса (много клубов с высокой альфой внахлёст) выглядит чёрной кляксой, а не дымом
        float rate = (0.05f + 0.22f * sev * sev + 0.08f * sev) * sizeScl * amount;
        if(rand.chance(Math.min(1f, rate * dt))){
            float ox = rand.range(half * 0.45f), oy = rand.range(half * 0.45f);
            //светлый пар → серый дым → тёмная копоть (совсем чёрный на тёмном полу не читается)
            float grey = Mathf.lerp(0.8f, 0.3f, Mathf.clamp(sev * 1.1f)) + rand.range(0.05f);
            float life = rand.random(160f, 240f) * (0.85f + sev * 0.35f);
            Sky.P p = Sky.smoke(b.x + ox, b.y + oy, 5f, life,
                2.5f + size * 0.1f, (5f + size * 0.24f) * (0.8f + sev * 0.55f) * rand.random(0.8f, 1.2f),
                grey, 0.22f + 0.2f * sev);
            if(flux){
                p.r = Mathf.lerp(p.r, 0.42f, 0.25f);
                p.g *= 0.94f;
                p.b *= 0.88f;
            }
            //подъём тормозит (плавучесть гаснет): столб выходит конечной высоты, у критики — почти вдвое выше;
            //наверху его сгибает верховой ветерок Sky — шлейф по ветру вместо шапки над реактором
            p.vh = rand.random(0.3f, 0.42f) * (0.8f + sev * 0.7f);
            p.dragH = 0.0045f;
            p.vx = rand.range(0.06f);
            p.vy = rand.range(0.06f);
            p.drag = 0.01f;
        }

        //угольки из щелей
        if(sev > 0.35f && rand.chance((sev - 0.35f) * 0.35f * sizeScl * amount * dt)){
            Sky.P p = Sky.ember(b.x + rand.range(half * 0.6f), b.y + rand.range(half * 0.6f), 4f, rand.random(40f, 75f),
                0.7f, rand.random(1.3f, 2f), 1f, flux ? 0.85f : rand.random(0.45f, 0.6f), flux ? 0.5f : 0.15f, 0.9f);
            p.vh = rand.random(0.35f, 0.7f);
            p.dragH = 0.01f;
            p.vx = rand.range(0.25f);
            p.vy = rand.range(0.25f);
            p.drag = 0.03f;
        }

        //у критики: искры с краёв и выбросы — несколько тёмных клубов разом
        if(sev > 0.7f){
            float c = (sev - 0.7f) / 0.3f;
            if(rand.chance(0.02f * c * sizeScl * amount * dt)){
                int n = rand.random(2, 4);
                for(int i = 0; i < n; i++){
                    float ang = rand.random(360f);
                    Puffs.spark(b.x + Mathf.cosDeg(ang) * half * 0.8f, b.y + Mathf.sinDeg(ang) * half * 0.8f, ang, rand.random(1f, 2.2f), rand.random(10f, 18f));
                }
            }
            if(rand.chance(0.008f * c * sizeScl * amount * dt)){
                int n = rand.random(2, 4);
                for(int i = 0; i < n; i++){
                    Sky.P p = Sky.smoke(b.x + rand.range(half * 0.3f), b.y + rand.range(half * 0.3f), 6f, rand.random(110f, 160f),
                        3f + size * 0.12f, 7f + size * 0.32f, rand.random(0.2f, 0.28f), 0.45f);
                    float ang = rand.random(360f);
                    p.vx = Mathf.cosDeg(ang) * rand.random(0.2f, 0.5f);
                    p.vy = Mathf.sinDeg(ang) * rand.random(0.2f, 0.5f);
                    p.drag = 0.02f;
                    p.vh = rand.random(0.7f, 1f);
                    p.dragH = 0.012f;
                }
            }
        }
    }

    /** Накал корпуса: тусклое красно-оранжевое пятно поверх блока, пульс учащается к критике; ночью — ещё и свет. */
    static void drawHeat(Building b, float sev, float size, boolean flux){
        float k = Mathf.clamp((sev - 0.2f) / 0.8f);
        if(k <= 0f) return;
        float pulse = 0.75f + 0.25f * Mathf.sin(time / (22f - 14f * k) + b.id);
        TextureRegion soft = Puffs.soft();
        Draw.z(zHeat);
        Draw.blend(Blending.additive);
        if(flux) Draw.color(1f, 0.62f, 0.3f, 0.28f * k * pulse * amount);
        else Draw.color(1f, 0.32f + 0.12f * k, 0.08f, 0.32f * k * pulse * amount);
        Draw.rect(soft, b.x, b.y, size * 1.5f, size * 1.5f);
        Draw.blend();
        if(Vars.state.rules.lighting){
            light.set(1f, flux ? 0.6f : 0.35f, 0.12f, 1f);
            Drawf.light(b.x, b.y, size * (1.6f + k * 1.4f), light, 0.55f * k * pulse * Math.min(amount, 1f));
        }
    }
}
