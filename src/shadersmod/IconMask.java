package shadersmod;

import arc.Core;
import arc.graphics.Blending;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.graphics.gl.FrameBuffer;
import arc.math.Mat;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.ScreenUtils;
import mindustry.Vars;
import mindustry.type.UnitType;

/**
 * Маски непрозрачности иконок юнитов 32×32 — чтобы резать на куски только то, что реально нарисовано.
 *
 * Без маски разрезание не знает, где у иконки пустота: куски выходили наполовину прозрачными, крутились вокруг
 * «невидимого» центра и весили как целые (а у тонких юнитов вроде flare большая часть кусков была пустой).
 *
 * Пиксели атласа во время игры недоступны (Core.atlas.getPixmap после загрузки модов бросает исключение,
 * картинки страниц уже выгружены), поэтому иконки один раз при загрузке рисуются в маленький кадровый буфер
 * сеткой 16×16 ячеек по 32 пикселя, и альфа читается обратно (glReadPixels). Это ~2 прохода на весь контент.
 * Сбой (нет FBO и т. п.) не страшен: без маски куски режутся по вписанному эллипсу, как раньше.
 *
 * Строка 0 маски — НИЗ иконки (так кладёт glReadPixels и так же y растёт в локальных координатах кусков).
 */
final class IconMask{
    static final int R = 32, PAGE = 512, PER = PAGE / R;

    static final ObjectMap<TextureRegion, byte[]> masks = new ObjectMap<>();
    /** «Клетка» юнита (цветные вставки, -cell): её куски перекрашиваются в цвет команды. Обычно она меньше fullIcon
     *  (в полной иконке ещё оружие и обводка), обе рисуются по центру юнита. */
    static final ObjectMap<UnitType, TextureRegion> cells = new ObjectMap<>();
    /** Маска клетки В КООРДИНАТАХ fullIcon (клетка вписана по центру в своём масштабе) — для проверки «есть ли вставка в куске». */
    static final ObjectMap<UnitType, byte[]> cellMasks = new ObjectMap<>();

    private IconMask(){}

    static byte[] get(TextureRegion r){
        return r == null ? null : masks.get(r);
    }

    /** Что рисовать в ячейку буфера: регион и его размер в долях ячейки (клетка меньше полной иконки). */
    static final class Entry{
        final TextureRegion region;
        final UnitType cellOf;
        final float sw, sh;

        Entry(TextureRegion region, UnitType cellOf, float sw, float sh){
            this.region = region;
            this.cellOf = cellOf;
            this.sw = sw;
            this.sh = sh;
        }
    }

    static void build(){
        Seq<Entry> list = new Seq<>();
        ObjectMap<TextureRegion, Boolean> seen = new ObjectMap<>();
        int skippedCells = 0;
        for(UnitType t : Vars.content.units()){
            TextureRegion f = t.fullIcon;
            if(f == null || !f.found()) continue;
            if(!seen.containsKey(f)){
                seen.put(f, true);
                list.add(new Entry(f, null, 1f, 1f));
            }
            //cellRegion без своего "-cell" — это запасной power-cell: его на юнит не кладём
            TextureRegion c = t.cellRegion;
            if(c != null && c.found() && Core.atlas.has(t.name + "-cell")){
                //клетка больше полной иконки не бывает у ванили; у чужих модов — пропускаем, чем гадать
                if(c.width <= f.width && c.height <= f.height){
                    cells.put(t, c);
                    list.add(new Entry(c, t, (float)c.width / f.width, (float)c.height / f.height));
                }else{
                    skippedCells++;
                }
            }
        }
        if(list.isEmpty()) return;

        FrameBuffer fb = null;
        Mat old = new Mat(Draw.proj());
        try{
            Draw.flush();
            fb = new FrameBuffer(PAGE, PAGE);
            int perPage = PER * PER;
            for(int start = 0; start < list.size; start += perPage){
                int end = Math.min(list.size, start + perPage);
                fb.begin(Color.clear);
                Draw.proj(0f, 0f, PAGE, PAGE);
                //без смешивания: альфа иконки пишется в буфер как есть
                Draw.blend(Blending.disabled);
                Draw.color();
                for(int k = start; k < end; k++){
                    int slot = k - start, ci = slot % PER, cj = slot / PER;
                    Entry e = list.get(k);
                    Draw.rect(e.region, ci * R + R / 2f, cj * R + R / 2f, R * e.sw, R * e.sh);
                }
                Draw.flush();
                byte[] px = ScreenUtils.getFrameBufferPixels(0, 0, PAGE, PAGE, false);
                fb.end();

                for(int k = start; k < end; k++){
                    int slot = k - start, ci = slot % PER, cj = slot / PER;
                    byte[] m = new byte[R * R];
                    for(int j = 0; j < R; j++){
                        int row = (cj * R + j) * PAGE + ci * R;
                        for(int i = 0; i < R; i++){
                            m[j * R + i] = px[(row + i) * 4 + 3];
                        }
                    }
                    Entry e = list.get(k);
                    if(e.cellOf != null) cellMasks.put(e.cellOf, m);
                    else masks.put(e.region, m);
                }
            }
            Log.info("[VFX+] icon masks: @ icons, @ unit cells (@ skipped: cell larger than icon)", masks.size, cellMasks.size, skippedCells);
        }catch(Throwable e){
            masks.clear();
            cells.clear();
            cellMasks.clear();
            Log.err("[VFX+] icon masks failed, shards fall back to ellipse", e);
        }finally{
            Draw.blend();
            Draw.proj(old);
            if(fb != null) fb.dispose();
        }
    }
}
