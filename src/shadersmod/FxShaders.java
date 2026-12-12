package shadersmod;

import arc.files.Fi;
import arc.graphics.gl.Shader;
import arc.util.Log;
import mindustry.Vars;

/**
 * Шейдеры пост-обработки. Грузятся лениво при первом кадре: файлы мода видны в Vars.tree только после загрузки
 * модов, а GL-контекст нужен живой. Если хоть один не скомпилировался (старый телефон, кривой драйвер) — мод
 * тихо выключает эффекты и пишет причину в лог, а не роняет игру посреди кадра.
 */
final class FxShaders{
    static Shader copy, bright, down, up, starSrc, streak, composite, reflect;

    private static boolean tried, ok;

    private FxShaders(){}

    /** true — всё скомпилировано и можно рисовать. */
    static boolean ready(){
        if(!tried){
            tried = true;
            try{
                Fi vert = Vars.tree.get("shaders/sfx-screen.vert");
                copy = make(vert, "copy");
                bright = make(vert, "bright");
                down = make(vert, "down");
                up = make(vert, "up");
                starSrc = make(vert, "starsrc");
                streak = make(vert, "streak");
                composite = make(vert, "composite");
                reflect = make(vert, "reflect");
                ok = true;
            }catch(Throwable t){
                Log.err("[VFX+] shaders failed to compile, post-processing disabled", t);
                ok = false;
            }
        }
        return ok;
    }

    private static Shader make(Fi vert, String name){
        return new Shader(vert, Vars.tree.get("shaders/sfx-" + name + ".frag"));
    }
}
