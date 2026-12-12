package shadersmod;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.TextureRegion;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.Rand;
import arc.util.Strings;
import arc.struct.ObjectMap;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.entities.bullet.BasicBulletType;
import mindustry.entities.bullet.BulletType;
import mindustry.entities.bullet.ShrapnelBulletType;
import mindustry.gen.Building;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.blocks.defense.turrets.ContinuousTurret;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.defense.turrets.LiquidTurret;
import mindustry.world.blocks.defense.turrets.PowerTurret;
import mindustry.world.blocks.defense.turrets.Turret;

/**
 * Ванильные гильзы всем турелям, цветом снаряда. Ванильная турель на КАЖДЫЙ выстрел зовёт
 * ammoUseEffect.at(точка за казёнником, rotation * sign(xOffset)); гильза в ванили есть только у пяти турелей
 * (duo, salvo, ripple, foreshadow, spectre), у остальных там Fx.none. Подменяем этот эффект обёрткой: при включённой
 * настройке она пускает одну из шести ванильных гильз (форма и полёт — копия Fx.casing*, отличается только цвет),
 * иначе зовёт исходный эффект — с выключенным модом всё как в ванили.
 *
 * Цвет: снаряд, который турель сейчас заряжает (peekAmmo) — у обычных пуль их «задний» цвет, у остальных hitColor,
 * иначе цвет предмета-боеприпаса; гильза остывает к серому, как ванильная (у той оранжевый → серый).
 * Энергетические турели (lancer, arc, meltdown, lustre, malign…) и жидкостные (wave, tsunami, sublimate) не трогаем:
 * выбрасывать им нечего. Огнемёты (scorch и модовые с ванильным пламенем выстрела) — тоже: топливо сгорает, гильз нет.
 * Чужой (модовый) эффект гильзы тоже не трогаем — это замысел автора мода.
 *
 * Сила выброса: у каждой турели своя копия гильзы, дальность и закрутка которой умножены на «силу» —
 * размер турели + урон текущего снаряда (логарифмически) + тряска выстрела. Duo ≈ ваниль (×1), salvo ≈ ×1.3,
 * ripple ≈ ×1.5, spectre ≈ ×1.8, foreshadow ≈ ×2.2. Сила снаряда передаётся в эффект через data (Float из кэша).
 */
final class CasingFx extends Effect{
    /** Не больше стольких гильз в секунду с одной турели (scorch стреляет 10 раз в секунду, ванильный duo — 3). */
    static final float maxPerSecond = 6f;
    /** Как у ванильных гильз — Layer.bullet, но чуть ниже захвата свечения PostFx: гильза цветом снаряда
     *  не должна светиться, как сам снаряд. */
    static final float zCasing = Layer.bullet - 0.1f;

    static final int C1 = 0, C2 = 1, C3 = 2, C4 = 3, C2D = 4, C3D = 5;
    static final Rand rand = new Rand();
    /** Цвет гильзы по снаряду — считается один раз на тип пули. */
    static final ObjectMap<BulletType, Color> colors = new ObjectMap<>();
    /** Сила выброса по снаряду (с учётом турели) — тоже один раз на тип пули; Float из кэша, без аллокаций на выстрел. */
    static final ObjectMap<BulletType, Float> forces = new ObjectMap<>();
    static final Float defForce = 1f;
    static final float minForce = 0.8f, maxForce = 2.6f;
    static final Color tint = new Color(), end = new Color();
    static TextureRegion casing;

    final Turret turret;
    final Effect original;
    final Effect shape;
    /** Доля выстрелов, на которые бросать гильзу. */
    final float chance;

    CasingFx(Turret turret, Effect original, int kind){
        super(30f, e -> {});
        this.turret = turret;
        this.original = original;
        //своя копия гильзы: сильнее турель — дольше летит (иначе дальняя гильза просто быстрее мелькала бы)
        float f = turretForce(turret);
        this.shape = makeShape(kind, Mathf.sqrt(f));
        lifetime = shape.lifetime;
        clip = shape.clip;

        int shots = turret.shoot == null ? 1 : Math.max(1, turret.shoot.shots);
        float perSecond = 60f / Math.max(turret.reload, 1f) * shots;
        chance = Mathf.clamp(maxPerSecond / Math.max(perSecond, 0.01f), 0.05f, 1f);
    }

    /** Повесить обёртку на все турели (вызывать после загрузки контента, один раз). */
    /** «турель сила, …» — в лог при установке (сила видна только в движении, по кадру её не сравнить). */
    static final StringBuilder forceLog = new StringBuilder();

    static int install(){
        casing = Core.atlas.find("casing");
        forceLog.setLength(0);
        int n = 0;
        for(Block b : Vars.content.blocks()){
            if(!(b instanceof Turret t) || t.ammoUseEffect instanceof CasingFx) continue;
            //энергетическим и жидкостным выбрасывать нечего (ContinuousLiquidTurret — тоже ContinuousTurret)
            if(t instanceof PowerTurret || t instanceof ContinuousTurret || t instanceof LiquidTurret) continue;
            if(isFlamethrower(t)) continue;
            Effect orig = t.ammoUseEffect == null ? Fx.none : t.ammoUseEffect;
            int kind = shapeFor(t, orig);
            if(kind < 0) continue;
            t.ammoUseEffect = new CasingFx(t, orig, kind);
            n++;
            if(forceLog.length() < 600) forceLog.append(forceLog.length() == 0 ? "" : ", ").append(t.name).append(' ').append(Strings.fixed(turretForce(t), 2));
        }
        return n;
    }

    /** Огнемёт: ванильный scorch и любые турели с ванильным пламенем выстрела (модовые огнемёты обычно берут его же). */
    static boolean isFlamethrower(Turret t){
        if(t == Blocks.scorch || flame(t.shootEffect)) return true;
        //у scorch пламя задано не турели, а каждому патрону — смотрим и их
        if(t instanceof ItemTurret it && it.ammoTypes.size > 0){
            for(BulletType type : it.ammoTypes.values()){
                if(!flame(type.shootEffect)) return false;
            }
            return true;
        }
        return false;
    }

    static boolean flame(Effect e){
        return e == Fx.shootSmallFlame || e == Fx.shootPyraFlame;
    }

    /** Ванильная гильза турели остаётся той же формы; турелям без гильзы — по размеру, как у ванильных соседей. */
    static int shapeFor(Turret t, Effect orig){
        if(orig == Fx.casing1) return C1;
        if(orig == Fx.casing2) return C2;
        if(orig == Fx.casing3) return C3;
        if(orig == Fx.casing4) return C4;
        if(orig == Fx.casing2Double) return C2D;
        if(orig == Fx.casing3Double) return C3D;
        if(orig != Fx.none) return -1;
        return t.size <= 1 ? C1 : t.size == 2 ? C2 : t.size == 3 ? C3 : C4;
    }

    /** Урон, по которому меряем «силу» снаряда: прямой + доля сплэша (у артиллерии прямого почти нет). */
    static float power(BulletType type){
        return Math.max(0f, type.damage) + Math.max(0f, type.splashDamage) * 0.6f;
    }

    /** Сила выброса: размер турели + урон (логарифм: разброс от 9 у duo до 1350 у foreshadow) + тряска выстрела. */
    static float force(Turret t, BulletType type){
        float dmg = type == null ? 10f : power(type);
        float f = 0.55f + 0.2f * t.size + 0.25f * (float)Math.log10(1f + dmg) + 0.04f * Math.max(0f, t.shake);
        return Mathf.clamp(f, minForce, maxForce);
    }

    /** Наибольшая сила по всем патронам турели — под неё растягиваем время полёта копии гильзы. */
    static float turretForce(Turret t){
        float best = force(t, null);
        if(t instanceof ItemTurret it){
            for(BulletType type : it.ammoTypes.values()) best = Math.max(best, force(t, type));
        }
        return best;
    }

    static float amount(){
        if(!FxSettings.on()) return 0f;
        return FxSettings.get(FxSettings.casings) / 100f;
    }

    @Override
    public void create(float x, float y, float rotation, Color color, Object data){
        float a = amount();
        if(a <= 0f || Vars.headless || Vars.state.isMenu()){
            if(original != Fx.none) original.create(x, y, rotation, color, data);
            return;
        }
        if(!rand.chance(Math.min(1f, chance * a))) return;
        BulletType type = ammoAt(x, y, rotation);
        shape.at(x, y, rotation, colorOf(type), forceOf(type));
    }

    /** Найти турель (точка выброса — её центр, сдвинутый назад на ammoEjectBack) и её текущий снаряд. */
    BulletType ammoAt(float x, float y, float rotation){
        float rot = Math.abs(rotation);
        Building b = Vars.world.buildWorld(x + Angles.trnsx(rot, turret.ammoEjectBack), y + Angles.trnsy(rot, turret.ammoEjectBack));
        if(!(b instanceof Turret.TurretBuild tb) || b.block != turret) return null;
        BulletType type = tb.peekAmmo();
        if(type != null && !colors.containsKey(type)){
            Item item = tb.ammo.size > 0 && tb.ammo.peek() instanceof ItemTurret.ItemEntry ie ? ie.item : null;
            colors.put(type, pick(type, item));
        }
        return type;
    }

    static Color colorOf(BulletType type){
        Color c = type == null ? null : colors.get(type);
        return c == null ? Pal.lightOrange : c;
    }

    Float forceOf(BulletType type){
        if(type == null) return defForce;
        Float f = forces.get(type);
        if(f == null){
            f = force(turret, type);
            forces.put(type, f);
        }
        return f;
    }

    static Color pick(BulletType type, Item item){
        Color c;
        if(type instanceof BasicBulletType bb){
            //задний цвет пули — насыщенный, им и отличаются патроны (медь, графит, кремний…); передний — почти белый
            c = new Color(bb.backColor).lerp(bb.frontColor, 0.3f);
        }else if(type instanceof ShrapnelBulletType sb){
            c = new Color(sb.toColor);
        }else if(!type.hitColor.equals(Color.white)){
            c = new Color(type.hitColor);
        }else if(item != null){
            c = new Color(item.color);
        }else{
            c = new Color(Pal.lightOrange);
        }
        //тёмная гильза (уголь, графит) на тёмном полу пропадает: подтянуть яркость, сохранив оттенок
        float v = Math.max(c.r, Math.max(c.g, c.b));
        if(v < 0.7f) c.lerp(Color.white, (0.7f - v) / Math.max(1f - v, 0.01f));
        c.a = 1f;
        return c;
    }

    // ---------- ванильные гильзы (Fx.casing*, v159), первый цвет — цвет снаряда ----------

    /** Ванильная гильза остывает «оранжевый → серый»; здесь — «цвет снаряда → он же наполовину серый»,
     *  иначе к середине полёта все гильзы одинаково серые и цвета не видно. */
    static void color(Effect.EffectContainer e, float alpha){
        tint.set(e.color);
        end.set(tint).lerp(Pal.lightishGray, 0.5f);
        Draw.color(tint.lerp(end, e.fin()));
        Draw.alpha(alpha);
    }

    /** Сила этого выстрела (data эффекта; по умолчанию — как ваниль). */
    static float f(Effect.EffectContainer e){
        return e.data instanceof Float v ? v : 1f;
    }

    /**
     * Копия ванильной Fx.casing* (v159): тот же путь, но дальность разлёта и разброс × сила выстрела, закрутка × √силы.
     * lifeScl — растяжение времени полёта под самую сильную гильзу этой турели.
     */
    static Effect makeShape(int kind, float lifeScl){
        return switch(kind){
            case C1 -> new Effect(30f * lifeScl, e -> {
                float f = f(e), sf = Mathf.sqrt(f);
                color(e, e.fout(0.3f));
                float rot = Math.abs(e.rotation) + 90f;
                int i = -Mathf.sign(e.rotation);

                float len = (2f + e.finpow() * 6f * f) * i;
                float lr = rot + e.fin() * 30f * i;
                Fill.rect(
                    e.x + Angles.trnsx(lr, len) + Mathf.randomSeedRange(e.id + i + 7, 3f * e.fin() * f),
                    e.y + Angles.trnsy(lr, len) + Mathf.randomSeedRange(e.id + i + 8, 3f * e.fin() * f),
                    1f, 2f, rot + e.fin() * 50f * i * sf
                );
            }).layer(zCasing);

            case C2 -> single(34f * lifeScl, 2f, 10f, 2f, 3f, false);
            case C3 -> single(40f * lifeScl, 4f, 9f, 2.5f, 4f, true);
            case C4 -> single(45f * lifeScl, 4f, 9f, 3f, 6f, true);
            case C2D -> twin(34f * lifeScl, 2f, 10f, 2f, 3f, false);
            default -> twin(40f * lifeScl, 4f, 9f, 2.5f, 4f, true);
        };
    }

    /** casing2/3/4: одна гильза в сторону знака rotation. randomAngle — у casing3/4 угол разлёта случайный, у casing2 плавный. */
    static Effect single(float life, float base, float reach, float w, float h, boolean randomAngle){
        return new Effect(life, e -> {
            color(e, e.fout(0.5f));
            float rot = Math.abs(e.rotation) + 90f;
            int i = -Mathf.sign(e.rotation);
            one(e, rot, i, base, reach, w, h, randomAngle);
        }).layer(zCasing);
    }

    /** casing2Double/3Double: две гильзы в обе стороны. */
    static Effect twin(float life, float base, float reach, float w, float h, boolean randomAngle){
        return new Effect(life, e -> {
            color(e, e.fout(0.5f));
            float rot = Math.abs(e.rotation) + 90f;
            for(int i : Mathf.signs){
                one(e, rot, i, base, reach, w, h, randomAngle);
            }
        }).layer(zCasing);
    }

    static void one(Effect.EffectContainer e, float rot, int i, float base, float reach, float w, float h, boolean randomAngle){
        float f = f(e), sf = Mathf.sqrt(f);
        float len = (base + e.finpow() * reach * f) * i;
        float lr = randomAngle ? rot + Mathf.randomSeedRange(e.id + i + 6, 20f * e.fin()) * i : rot + e.fin() * 20f * i;
        Draw.rect(casing,
            e.x + Angles.trnsx(lr, len) + Mathf.randomSeedRange(e.id + i + 7, 3f * e.fin() * f),
            e.y + Angles.trnsy(lr, len) + Mathf.randomSeedRange(e.id + i + 8, 3f * e.fin() * f),
            w, h, rot + e.fin() * 50f * i * sf
        );
    }
}
