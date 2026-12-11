# FFA ��

��ࢥ� Paper 1.21.4, Java 21, 50 ᫮⮢. ���� � ����� world. ffa_baseline �㦨� �⠫���� ����⠭�������. ������� Java 1.21.4-26.2 �����⥫쭮.

1. � ��⠫��� ��室����� �믮���� `mvn package` ��� JDK 21. �������� `target/ffa-kb-1.0.jar` � ����� plugins �ࢥ�.
2. ��⠭���� [Paper 1.21.4](https://papermc.io/downloads/paper), [AuthMeReloaded 6.0.1 ��� ��ࠢ����� ����� ���� ����](https://github.com/AuthMe/AuthMeReloaded/releases), [ViaVersion � �����প�� 26.2](https://github.com/ViaVersion/ViaVersion/releases) � [GrimAC](https://modrinth.com/plugin/GrimAC). � ����窥 ���᪠ Grim �஢���� �����প� Paper 1.21.4 � ������ 26.2. ��� ��饣� ᪨�� �㦥� [SkinsRestorer](https://skinsrestorer.net/).
3. �������� world, ffa_baseline, server.properties � commands.yml � ��७� ������ �ࢥ�. �⠫�� �� �ᯮ���� ��� ��஢�� ���. �� ������ eula.txt �ਬ�� EULA ᠬ����⥫쭮, �᫨ ᮣ����.
4. ��᫥ ᮧ����� ���䨣�� ��⠭���� �ࢥ�. � ViaVersion ��⠭���� `block-versions: ["<1.21.4", ">26.2"]`. � AuthMe ������ ��易⥫��� ॣ������ ⨯� PASSWORD, ��⠭���� `secondArg: NONE`, �⪫��� preJoin/postJoin ������� � ��ᨨ. ��⠭���� �� ᮮ�饭�� ru, ����� �������� �� �室� � ������ 10 ᨬ�����. �ᯮ���� BCRYPT. ������ ������� /reg, /register, /login �� ���ਧ�樨. ��⠢�� online-mode=true ��� �஢�ન �����⮢ Minecraft.
5. ��� ��饣� ᪨�� �������� skin-name ������ ᪨��, ��ॣ����஢������ � SkinsRestorer, ��� ������ ������ Minecraft � ᪨���. ���⮥ ���� ��⠢��� ���譨� ��� ������.
6. �஢���� /reg, /login, ᬥ���, ����� � /ffareset �� ������� 1.21.4 � 26.2 ��। ����⨥�. ��� ��� ����⠭������� ᫮���� ��᪮�쪮 ������ ��� � ���� Y=70, �뫥�� ���� � �஢���� �㭤�. �� ���������� ��ந⥫��⢮ � ࠡ�� � ���⥩��ࠬ� �६���� �ਮ�⠭����������.

����⠭������� ����� 20 �����, ����� ����� 15 � plugins/FFA-KB/config.yml. ������ ����⠭�������� ��᫥����� ��������� �� �뢠��� Y � �ਥ��஬ �� 60 ᥪ㭤 �� 20 TPS. ����讥 �᫮ ��������� � ����㧪� 砭��� ����� 㤫����� 横�. ����� ��ࠡ�⠭ Y=70, ��ப� ��७������ �� ������ ����㯭�� �����孮���. ��� �஢�ન ���� /ffareset.

����� �몫��� ����஢���� ���짮��⥫�᪨� ������ �१ commands.log: false � spigot.yml ��। ����⨥� �ࢥ�. ��� �ᨫ����� ����� AuthMe ᬮ��� ��ࠬ���� PacketEvents � ���㬥��樨 ��襩 ᡮન.


## Голосовой чат

В артефакт сборки добавляется Simple Voice Chat 2.6.27 для Paper. Скопируйте JAR в `plugins/` и перезапустите сервер. Выделите в панели хостинга UDP-порт для голоса. Стандартный порт — 24454/UDP. Если хостинг выделил другой порт, укажите его в `plugins/voicechat/voicechat-server.properties` в параметре `port` и перезапустите сервер. Для голосового чата каждый игрок устанавливает клиентский мод Simple Voice Chat под свою версию Minecraft. Обычный вход на сервер доступен и без мода. Проверить подключение можно командой `/voicechat test <ник>` после настройки UDP.

[Плагин для Paper](https://modrinth.com/plugin/simple-voice-chat/version/3Br8wxJY) · [Клиентский мод](https://modrinth.com/mod/simple-voice-chat)

## Отделка брони и обязательные ресурс-паки

Возьми броню в основную руку и введи `/armortrimedit set silence gold`. Сначала указывается рисунок, затем материал. Команда `/armortrimedit remove` снимает отделку. ArmorTrimEdit входит в папку `plugins/` новой сборки.

После загрузки ZIP на файловый хост добавь в `plugins/FFA-KB/config.yml` по записи на каждый пакет. Для каждого ZIP нужна прямая HTTPS-ссылка и SHA-1 файла. Порядок записей определяет порядок наложения ресурсов. Minecraft запрашивает пакеты при входе и пускает в FFA после успешной загрузки и авторизации.

```yaml
required-resource-packs:
  - url: "https://example.com/pack-one.zip"
    sha1: "<40 шестнадцатеричных символов>"
  - url: "https://example.com/pack-two.zip"
    sha1: "<40 шестнадцатеричных символов>"
```

Проверь модели и текстуры с клиентами 1.21.4 и 26.2. Если загрузка занимает больше времени, увеличь тайм-аут входа и регистрации в AuthMe. Удали настройки пакетов из server.properties, если они уже там заданы, чтобы избежать повторного запроса.
