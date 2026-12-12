ActorKit 0.1.0 — запись игроков и мобов (Fabric, Minecraft 26.2, клиентский мод)

СБОРКА
Нужны: Java 25 и Gradle 9.5.1.
  gradle build
Готовый мод: build/libs/actorkit-0.1.0.jar  (файл с -sources не нужен)

Без компьютера: загрузи проект в репозиторий GitHub. Сборка запустится сама
(вкладка Actions -> build -> Artifacts -> actorkit-jar).

ИГРА
Нужны Fabric Loader и Fabric API для 26.2. Положи jar в папку mods.
  /actorkit start   — начать запись
  /actorkit stop    — закончить, файл: <папка игры>/actorkit/take_<дата>.json
  /actorkit         — статус
