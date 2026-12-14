package shadersmod;

import arc.graphics.Color;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.math.Mathf;
import arc.math.Rand;
import mindustry.Vars;
import mindustry.graphics.Layer;

/**
 * Налёт на полу вокруг постройки: лужи (масло, вода) и просыпанный порошок. Картинки пекутся один раз по размеру блока,
 * в кадре это один-два спрайта под постройкой, так что крышка блока остаётся чистой.
 * Лужа — это две картинки: тело и блики по краю; цвет и плотность каждой задаёт тот, кто рисует.
 */
final class Stains{
    static final float zStain = Layer.blockUnder + 0.15f;

    static final int sizes = 4, variants = 3, cell = 256, cols = 4;
    /** Насколько пятно выходит за край блока. */
    static final float reach = 9f;
    static final int maxPools = 7;

    static TextureRegion[] bodies, shines, powders;
    /** Середины луж каждой картинки (x, y, радиус) — по ним идут круги и пузыри. */
    static final float[][] pools = new float[sizes * variants][];
    static final Rand rand = new Rand();

    private Stains(){}

    private static int index(int blockSize, int id){
        return (Mathf.clamp(blockSize, 1, sizes) - 1) * variants + id % variants;
    }

    private static float side(int blockSize){
        int size = Mathf.clamp(blockSize, 1, sizes);
        return (size * Vars.tilesize / 2f + reach) * 2f * blockSize / size;
    }

    /** Лужи: тело и блики. Не поворачиваются — свет на всех падает с одной стороны. */
    static void puddle(float x, float y, int blockSize, int id, Color body, float bodyAlpha, Color shine, float shineAlpha){
        if(bodyAlpha <= 0.005f) return;
        if(bodies == null) bakePuddles();
        int i = index(blockSize, id);
        float d = side(blockSize);
        Draw.z(zStain);
        Draw.color(body.r, body.g, body.b, Math.min(bodyAlpha, 1f));
        Draw.rect(bodies[i], x, y, d, d);
        Draw.color(shine.r, shine.g, shine.b, Math.min(shineAlpha, 1f));
        Draw.rect(shines[i], x, y, d, d);
    }

    /** Намокшая земля под лужами воды: без неё на светлом песке лужа выглядит мутным пузырём. */
    static void damp(float x, float y, int blockSize, int id, Color c, float alpha){
        if(alpha <= 0.005f) return;
        if(bodies == null) bakePuddles();
        float[] spots = pools[index(blockSize, id)];
        TextureRegion soft = Puffs.soft();
        Draw.z(zStain - 0.01f);
        Draw.color(c.r, c.g, c.b, Math.min(alpha, 1f));
        for(int i = 0; i < spots.length; i += 3){
            float d = spots[i + 2] * 6.5f;
            Draw.rect(soft, x + spots[i], y + spots[i + 1], d, d);
        }
    }

    /** Просыпанный порошок. */
    static void powder(float x, float y, int blockSize, int id, Color c, float alpha){
        if(alpha <= 0.005f) return;
        if(powders == null) bakePowders();
        float d = side(blockSize);
        Draw.z(zStain - 0.02f);
        Draw.color(c.r, c.g, c.b, Math.min(alpha, 1f));
        Draw.rect(powders[index(blockSize, id)], x, y, d, d, id / variants % 4 * 90f);
    }

    /** Середины луж в мировых единицах от середины блока тройками x, y, радиус; null, пока картинки не готовы. */
    static float[] pools(int blockSize, int id){
        return pools[index(blockSize, id)];
    }

    private static void bakePuddles(){
        int count = sizes * variants;
        Pixmap pix = sheet(count * 2);
        float[] body = new float[cell * cell], shine = new float[cell * cell];
        for(int i = 0; i < count; i++){
            int size = i / variants + 1;
            float half = size * Vars.tilesize / 2f, radius = half + reach, scl = cell / 2f / radius;
            for(int k = 0; k < cell * cell; k++) body[k] = shine[k] = 0f;
            rand.setSeed(i * 7919L + 3L);
            pools[i] = liquid(body, shine, radius, scl, half, size);
            put(pix, i, body);
            put(pix, count + i, shine);
        }
        TextureRegion[] all = regions(pix, count * 2);
        bodies = new TextureRegion[count];
        shines = new TextureRegion[count];
        System.arraycopy(all, 0, bodies, 0, count);
        System.arraycopy(all, count, shines, 0, count);
    }

    private static void bakePowders(){
        int count = sizes * variants;
        Pixmap pix = sheet(count);
        float[] alpha = new float[cell * cell];
        for(int i = 0; i < count; i++){
            int size = i / variants + 1;
            float half = size * Vars.tilesize / 2f, radius = half + reach, scl = cell / 2f / radius;
            for(int k = 0; k < cell * cell; k++) alpha[k] = 0f;
            rand.setSeed(i * 7919L + 131L);
            grains(alpha, radius, scl, half, size);
            put(pix, i, alpha);
        }
        powders = regions(pix, count);
    }

    /** Обе стороны листа — степени двойки: иначе на старых GPU уровни уменьшения не строятся. */
    private static Pixmap sheet(int count){
        return new Pixmap(cell * cols, cell * Mathf.nextPowerOfTwo((count + cols - 1) / cols));
    }

    private static void put(Pixmap pix, int i, float[] alpha){
        int ox = (i % cols) * cell, oy = (i / cols) * cell;
        for(int y = 0; y < cell; y++){
            for(int x = 0; x < cell; x++){
                pix.set(ox + x, oy + y, Color.rgba8888(1f, 1f, 1f, Mathf.clamp(alpha[y * cell + x])));
            }
        }
    }

    private static TextureRegion[] regions(Pixmap pix, int count){
        Texture tex = new Texture(pix, true);
        tex.setFilter(Texture.TextureFilter.mipMapLinearLinear, Texture.TextureFilter.linear);
        pix.dispose();
        TextureRegion[] out = new TextureRegion[count];
        for(int i = 0; i < count; i++){
            out[i] = new TextureRegion(tex, (i % cols) * cell, (i / cols) * cell, cell, cell);
        }
        return out;
    }

    /**
     * Лужи у стенок: капли одной лужи сливаются в общий контур (поле r²/d² по всем кругам), по краю, обращённому
     * к свету, — блик. Вокруг мелкие брызги.
     */
    private static float[] liquid(float[] body, float[] shine, float radius, float scl, float half, int size){
        int count = Math.min(2 + size, maxPools);
        float turn = rand.random(360f);
        float[] centres = new float[count * 3];
        float[] xs = new float[6], ys = new float[6], rs = new float[6];
        for(int p = 0; p < count; p++){
            float ang = turn + p * 360f / count + rand.range(20f);
            //по квадратной стенке, а не по кругу: иначе в углах лужи целиком под блоком
            float cos = Mathf.cosDeg(ang), sin = Mathf.sinDeg(ang);
            float edge = half / Math.max(Math.abs(cos), Math.abs(sin));
            float out = edge + rand.random(1.2f, 3.2f);
            float cx = cos * out, cy = sin * out;
            float big = rand.random(1.6f, 2.5f) * (size >= 3 ? 1.2f : 1f);
            int n = 4 + rand.random(2);
            for(int j = 0; j < n; j++){
                //капли тянутся вдоль стенки, а одна-две отползают от неё
                float along = j == 0 ? 0f : rand.range(big * 2f), away = j == 0 ? 0f : rand.range(big * 0.8f);
                xs[j] = cx - sin * along + cos * away;
                ys[j] = cy + cos * along + sin * away;
                rs[j] = big * (j == 0 ? 1f : rand.random(0.35f, 0.7f));
            }
            metaball(body, shine, radius, scl, xs, ys, rs, n);
            centres[p * 3] = cx;
            centres[p * 3 + 1] = cy;
            centres[p * 3 + 2] = big;
        }
        int drops = 5 + size * 4;
        for(int j = 0; j < drops; j++){
            float ang = rand.random(360f);
            float edge = half / Math.max(Math.abs(Mathf.cosDeg(ang)), Math.abs(Mathf.sinDeg(ang)));
            float out = edge + rand.random(0.8f, reach - 1.5f);
            xs[0] = Mathf.cosDeg(ang) * out;
            ys[0] = Mathf.sinDeg(ang) * out;
            rs[0] = rand.random(0.25f, 0.65f);
            metaball(body, shine, radius, scl, xs, ys, rs, 1);
        }
        return centres;
    }

    private static void metaball(float[] body, float[] shine, float radius, float scl, float[] xs, float[] ys, float[] rs, int n){
        float x0 = radius, x1 = -radius, y0 = radius, y1 = -radius;
        for(int j = 0; j < n; j++){
            x0 = Math.min(x0, xs[j] - rs[j] * 2.2f);
            x1 = Math.max(x1, xs[j] + rs[j] * 2.2f);
            y0 = Math.min(y0, ys[j] - rs[j] * 2.2f);
            y1 = Math.max(y1, ys[j] + rs[j] * 2.2f);
        }
        int px0 = Math.max(0, (int)((x0 + radius) * scl)), px1 = Math.min(cell - 1, (int)((x1 + radius) * scl) + 1);
        int py0 = Math.max(0, (int)((radius - y1) * scl)), py1 = Math.min(cell - 1, (int)((radius - y0) * scl) + 1);
        for(int py = py0; py <= py1; py++){
            for(int px = px0; px <= px1; px++){
                float x = (px + 0.5f) / scl - radius, y = radius - (py + 0.5f) / scl;
                float f = 0f, gx = 0f, gy = 0f;
                for(int j = 0; j < n; j++){
                    float dx = x - xs[j], dy = y - ys[j];
                    float d2 = Math.max(dx * dx + dy * dy, 0.04f), r2 = rs[j] * rs[j];
                    f += r2 / d2;
                    gx -= 2f * r2 * dx / (d2 * d2);
                    gy -= 2f * r2 * dy / (d2 * d2);
                }
                float len = Math.max(Mathf.len(gx, gy), 0.0001f);
                //расстояние до края внутрь, в мировых единицах
                float inside = Math.min((f - 1f) / len, 3f);
                float cover = Mathf.clamp(inside * scl + 0.5f);
                if(cover <= 0f) continue;
                int k = py * cell + px;
                body[k] = Math.max(body[k], cover);
                //насколько край смотрит вверх-влево, откуда падает свет
                float lit = (gx * 0.6f - gy * 0.8f) / len;
                float rim = cover * Mathf.clamp((0.75f - inside) / 0.3f) * Mathf.clamp((lit - 0.45f) * 2.5f);
                float thin = cover * Mathf.clamp((0.32f - inside) / 0.2f) * 0.35f;
                shine[k] = Math.max(shine[k], Math.max(rim, thin));
            }
        }
    }

    /** Порошок: мягкий налёт вдоль стенок и зёрна, гуще у блока и редеющие наружу. */
    private static void grains(float[] alpha, float radius, float scl, float half, int size){
        //пятна налёта — неровные, чтобы не получилась ровная рамка
        int patches = 14 + size * 8;
        for(int j = 0; j < patches; j++){
            int side = j % 4;
            float along = rand.range(half + 1.5f), out = half + rand.random(1f) * rand.random(1f) * 4.5f;
            float px = side == 0 ? out : side == 2 ? -out : along;
            float py = side == 1 ? out : side == 3 ? -out : along;
            disc(alpha, radius, scl, px, py, rand.random(1.6f, 3.4f), rand.random(0.14f, 0.3f), true);
        }
        int grains = 90 + size * 70;
        for(int j = 0; j < grains; j++){
            int side = j % 4;
            float along = rand.range(half + 3f), out = half - 0.3f + rand.random(1f) * rand.random(1f) * 6.2f;
            float px = side == 0 ? out : side == 2 ? -out : along;
            float py = side == 1 ? out : side == 3 ? -out : along;
            disc(alpha, radius, scl, px, py, rand.random(0.18f, 0.55f), rand.random(0.55f, 0.95f), false);
        }
    }

    /** Круг в мировых единицах от середины картинки; soft — края тают, иначе чёткие в один пиксель. */
    private static void disc(float[] alpha, float radius, float scl, float cx, float cy, float r, float a, boolean soft){
        int x0 = Math.max(0, (int)((cx - r + radius) * scl) - 1), x1 = Math.min(cell - 1, (int)((cx + r + radius) * scl) + 1);
        int y0 = Math.max(0, (int)((radius - cy - r) * scl) - 1), y1 = Math.min(cell - 1, (int)((radius - cy + r) * scl) + 1);
        for(int y = y0; y <= y1; y++){
            for(int x = x0; x <= x1; x++){
                float wx = (x + 0.5f) / scl - radius, wy = radius - (y + 0.5f) / scl;
                float d = Mathf.len(wx - cx, wy - cy);
                float cover = soft ? Math.min(1f, Mathf.clamp(1f - d / r) * 1.6f) : Mathf.clamp((r - d) * scl + 0.5f);
                if(cover <= 0f) continue;
                int k = y * cell + x;
                float add = a * cover;
                alpha[k] = add + alpha[k] * (1f - add);
            }
        }
    }
}
