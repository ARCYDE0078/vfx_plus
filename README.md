# VFX+ для Mindustry

Визуальный мод: пост-обработка, тени, осколки, отражения в воде, взлёт капсул с высотой и многое другое.
Работает только на вашей стороне — можно играть на любом сервере, у других игроков ничего не меняется.

[English below](#english)

![Отражения и волны на воде](docs/water.jpg)

## Установка

В игре: **Модификации → Импортировать модификацию → Импортировать модификацию с GitHub** и ввести

```
ARCYDE0078/vfx_plus
```

Или скачать `vfx_plus.jar` из [последнего релиза](https://github.com/ARCYDE0078/vfx_plus/releases/latest) и положить в папку модов.
Нужна сборка игры **158 или новее**. В jar есть `classes.dex` для Android, но на телефоне мод пока не проверялся.

## Что умеет

- **Картинка:** свечение, цветокоррекция, виньетка, лучи-звёзды на ярких точках (по умолчанию выключены).
- **Тени** от построек и рельефа и свои тени юнитов (по форме юнита, с мягким краем); в кампании они меняются по времени суток.
- **Свет:** вспышки и взрывы освещают всё вокруг, а стены отбрасывают от них тени; в темноте — мягкие тени от света освещателей и ядер; подсвеченные грани блоков.
- **Разрушение:** юниты и постройки разлетаются на куски своего спрайта, смерть зависит от добившего снаряда, из построек высыпаются ресурсы.
- **Жидкости:** отражения юнитов, пуль и света; волны от кораблей, шагов и снарядов; с облитых юнитов капает.
- **Бой и стройка:** следы двигателей, гильзы у всех турелей на патронах, частицы по типу пола, дым повреждённых юнитов.
- **Производство:** свои эффекты у плавилен, буров, заводов и генераторов. Нефтяная вышка и гидронасос оставляют лужи, смесители припорашивают пол, камера окисления светится боком, отдающим тепло.
- **Сборка юнитов:** юнит печатается по частям (корпус, оружие и т. д.) в углах завода, детали едут к нему по осям, привариваются, и швы со временем гаснут. У Эрекира T4/T5 детали растут внутри блоков и вытаскиваются из них.
- **Силовые узлы** Серпуло и Эрекира мягко пульсируют по мере нагрузки.
- **Следы гусениц** остаются у всех танков (в том числе модовых), цвет и глубина зависят от пола; на воде и под постройками следов нет.
- **Пожары:** дым зависит от того, что горит, и тем гуще, чем больше запас горючего.
- **Погода:** лужи, молнии, снежный покров, мгла, светящиеся споры.
- **Реакторы и пуски:** столб дыма у перегретого реактора, объёмный взлёт и посадка капсул.
- **Свечение** тория и кинетического сплава.

![Ночь: лазеры, рельса, дым](docs/night.jpg)
![Осколки при разрушении](docs/shards.jpg)
![Взлёт капсул](docs/launch.jpg)
![Тени в разное время суток](docs/shadows.jpg)

## Управление и настройки

**F2** — включить или выключить пост-обработку, чтобы сравнить (переназначается в настройках управления).

Всё остальное — в разделе настроек **VFX+**:

- **Качество:** Низкое, Среднее, Высокое, Ультра — влияет на скорость игры («Низкое» — для слабых устройств и телефонов).
- **Стиль:** Яркий или Мягкий — меняет только вид.
- Почти каждый эффект можно настроить или отключить отдельно.

<img src="docs/settings.jpg" width="420" alt="Настройки VFX+">

## Сборка

Нужен JDK 17.

```bash
./gradlew jar          # только ПК: build/libs/vfx_plusDesktop.jar
bash build-android.sh  # ПК + Android: build/libs/vfx_plus.jar
```

Для второй команды нужны `r8.jar` и `android21.jar` — откуда их взять, написано в начале `build-android.sh`.

---

## English

A client-side visual mod for Mindustry (build **158+**). Safe for multiplayer: nothing changes on the server or for other players.

**Install:** Mods → Import Mod → Import From GitHub → `ARCYDE0078/vfx_plus`, or drop `vfx_plus.jar` from the [latest release](https://github.com/ARCYDE0078/vfx_plus/releases/latest) into your mods folder.
The jar includes `classes.dex` for Android, but it has not been tested on a phone yet.

**Features**

- Bloom, color grading, vignette, optional star streaks.
- Building, terrain and unit shadows (shaped like the unit, soft-edged); in the campaign they follow the time of day.
- Flashes and explosions light their surroundings and walls cast shadows from them; soft illuminator and core shadows in the dark; highlighted block faces.
- Units and buildings shatter into pieces of their own sprites; deaths depend on the killing shot; buildings spill their items.
- Reflections in liquids; waves from ships, steps and shells; liquids drip off units.
- Engine trails, turret casings, floor-dependent build particles, smoke from damaged units.
- Custom effects for smelters, drills, factories and generators: extractors leave oil pools and wet ground, mixers dust the floor, the oxidation chamber glows on its heat side.
- Fire smoke that depends on what burns and how much of it there is.
- Weather: puddles, lightning, snow cover, haze.
- Reactor smoke columns; launch and landing pods with real height.
- Glowing thorium and surge alloy.

**F2** toggles post-processing. Quality presets (Low … Ultra), style presets (Vivid / Soft) and per-effect options are in the **VFX+** settings section.
