package shadersmod;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.Texture;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.FrameBuffer;
import arc.math.Mathf;
import arc.util.Time;

/**
 * Марево над раскалёнными местами. Буфер смещений в четверть экрана: rg = 0.5 + сдвиг, нейтраль — 128/255.
 * Над каждым источником вверх всплывают мягкие пятна со своим сдвигом; итоговый шейдер (sfx-composite) берёт по нему
 * сцену со смещением. Буфер рисуется только в кадрах, где источники есть, иначе проход стоит ноль.
 */
final class Haze{
    static final int max = 48;
    /** Наибольший сдвиг картинки, в единицах мира. */
    static final float shift = 0.7f;

    static final float[] sources = new float[max * 5];
    static int count;
    static FrameBuffer buffer;
    static final Color neutral = new Color(128f / 255f, 128f / 255f, 0f, 1f);

    private Haze(){}

    static void add(float x, float y, float radius, float strength, float seed){
        if(count >= max || strength <= 0.02f) return;
        int o = count++ * 5;
        sources[o] = x;
        sources[o + 1] = y;
        sources[o + 2] = radius;
        sources[o + 3] = Math.min(strength, 1f);
        sources[o + 4] = seed;
    }

    /**
     * Вызывает PostFx после захвата сцены (камера батча в этот момент — мировая). Источники кадра потребляются.
     * @return true — буфер заполнен и его надо применить.
     */
    static boolean render(){
        if(count == 0) return false;
        int w = Math.max(Core.graphics.getWidth() / 4, 2), h = Math.max(Core.graphics.getHeight() / 4, 2);
        if(buffer == null){
            buffer = new FrameBuffer(w, h);
            buffer.getTexture().setFilter(Texture.TextureFilter.linear);
        }else if(buffer.getWidth() != w || buffer.getHeight() != h){
            buffer.resize(w, h);
            buffer.getTexture().setFilter(Texture.TextureFilter.linear);
        }

        TextureRegion soft = Puffs.soft();
        float time = Time.time;
        Draw.flush();
        buffer.begin(neutral);
        for(int i = 0; i < count; i++){
            int o = i * 5;
            float x = sources[o], y = sources[o + 1], r = sources[o + 2], s = sources[o + 3], seed = sources[o + 4];
            for(int j = 0; j < 7; j++){
                float phase = (time / 70f + j / 7f + seed * 0.137f) % 1f;
                float px = x + Mathf.sin(phase * 7f + j * 1.9f + time / 19f + seed) * r * 0.35f;
                float py = y - r * 0.3f + phase * r * 1.8f;
                float rad = r * (0.4f + 0.35f * phase);
                float ox = Mathf.sin(time / 6.5f + j * 2.4f + phase * 9f + seed) * 0.5f;
                float oy = Mathf.cos(time / 8f + j * 1.7f + phase * 11f) * 0.5f;
                Draw.color(0.5f + ox, 0.5f + oy, 0f, s * Mathf.sin(phase * Mathf.PI) * 0.9f);
                Draw.rect(soft, px, py, rad * 2f, rad * 2f);
            }
        }
        Draw.flush();
        Draw.color();
        buffer.end();
        count = 0;
        return true;
    }
}
