# PlayerManager ✨

*A powerful and intuitive Minecraft plugin for efficient player management.*

## PlayerManager v2.1.1 is out! 🚀

![Paper](https://img.shields.io/badge/Paper-1.16.1--26.x-success?logo=minecraft) 
![Spigot](https://img.shields.io/badge/Spigot-1.16.1--26.x-success?logo=minecraft)
![Purpur](https://img.shields.io/badge/Purpur-1.16.1--26.x-success?logo=minecraft)
![Folia](https://img.shields.io/badge/Folia-Supported-success?logo=minecraft)
![Sponge](https://img.shields.io/badge/Sponge-Native%20Integration-blue?logo=minecraft)

**Target platforms:**
- Paper, Spigot and Purpur
- Folia (native scheduler integration)
- SpongeVanilla (native Sponge API integration)

The project targets Minecraft versions from **1.16.1 to 26.x** on Bukkit-based platforms. Exact compatibility depends on the server build.

❤️ This is my **first plugin**, crafted with love for the Minecraft community.

---

![PlayerManager](https://cdn.modrinth.com/data/cached_images/7922f0180102ac13001a15362fc2a6fbcd2bad12.png)

---

## 📌 Links

[![Discord](https://img.shields.io/badge/Discord-Join-blue?logo=discord&logoColor=white)](https://discord.gg/72mzBTckKC)
[![YouTube](https://img.shields.io/badge/YouTube-Subscribe-red?logo=youtube&logoColor=white)](https://www.youtube.com/@Stepanyaa)
[![GitHub](https://img.shields.io/badge/GitHub-Repo-yellow?logo=github&logoColor=white)](https://github.com/Stepanyaa/PlayerManager)
[![Modrinth](https://img.shields.io/badge/Modrinth-Download-1bd96a?logo=modrinth&logoColor=white)](https://modrinth.com/project/playermanagers)

---

# English

## Key Features 🚀

### 👥 Player Management
- **Advanced GUI** – paginated player list with search and convenient filters.
- **Player Search** – search by player name or UUID.
- **Player Filters** – view all players, online players, offline players, banned players, or recently disconnected players.
- **Detailed Player Profiles** – UUID, first played, last login, last logout, activity status and ban information.
- **Recent Disconnect Tracking** – record disconnect reasons, server, world, coordinates and whether the player left during combat.
- **Persistent GUI State** – remembers the last opened menu, page and selected player after reconnecting.

### ⚡ Player Actions
- **Teleportation** – teleport to a player or bring a player to you.
- **Inventory Inspection** – inspect and edit player inventories.
- **Ender Chest Inspection** – inspect and edit Ender Chests.
- **Offline Inventory Editing** – changes to offline players' inventories are saved and applied when they next join.
- **Gamemode Management** – change an online player's gamemode through the GUI.
- **IP Search** – find player accounts associated with an IP address and inspect account information.
- **SkinsRestorer Integration** – retrieve player skin information for profile displays when SkinsRestorer is installed.

### 🛡️ Punishment System
- Permanent bans and temporary bans.
- Player kicks.
- Warnings and mutes through compatible server commands.
- Unbans.
- Configurable punishment reasons and messages.
- Automatic ban backend detection:
  - LiteBans
  - AdvancedBan
  - LibertyBans
  - BanManager
  - CMI
  - Essentials / EssentialsX
  - Built-in Bukkit ban list as a fallback.

### 🔒 Jail System
- Jail and unjail players through the GUI or commands.
- Temporary and permanent jail actions.
- Jail history with information about the administrator, reason, duration and provider.
- Automatic provider detection and configurable priority.
- Supported integrations:
  - EssentialsX
  - CMI
  - DeluxeJails
  - Jails
  - JailSystem
  - AdvancedBan
  - LiteBans
  - Prison
- Custom jail providers can also be configured.

### 📝 Staff Tools
- **Player Notes** – create, view and delete private administrative notes.
- **Player Tags** – assign and remove configurable administrative tags.
- Custom tag names, colors, descriptions and icons.
- Dedicated GUI menus and permission control for staff tools.

### 🌍 Localization
- Automatic player-language detection.
- Seven included languages:
  - English (en_us)
  - Russian (ru_ru)
  - German (de_de)
  - French (fr_fr)
  - Turkish (tr_tr)
  - Polish (pl_pl)
  - Brazilian Portuguese (pt_br)
- Configurable fallback language.
- Custom language files can be added.

### 💾 Storage & Configuration
- SQLite storage with automatic YAML fallback if SQLite is unavailable.
- Persistent inventory snapshots and skin data.
- Automatic cleanup of inactive player records.
- Configurable GUI features and administrative tools.
- Configurable player activity statuses.
- Configurable punishment and jail settings.
- Reloadable configuration and language files.

---

## Commands & Permissions ⚙️

**Main command:** `/playermanager`, `/pm`

### Main Commands

| Command | Description |
|---|---|
| `/pm` | Open the last PlayerManager menu |
| `/pm gui` | Open the player management GUI |
| `/pm reload` | Reload configuration and language files |
| `/pm reset` | Reset search filters |
| `/pm ban <player> [reason]` | Permanently ban a player |
| `/pm tempban <player> <duration> [reason]` | Temporarily ban a player |
| `/pm kick <player> [reason]` | Kick an online player |
| `/pm warn <player> [reason]` | Warn an online player |
| `/pm mute <player> [reason]` | Mute an online player |
| `/pm unban <player>` | Unban a player |
| `/pm jail <player> [jail] [duration] [reason]` | Jail a player |
| `/pm unjail <player>` | Release a player from jail |
| `/pm teleport <player>` | Teleport to a player |
| `/pm inventory <player>` | Inspect a player's inventory |
| `/pm search-ip <ip>` | Search for accounts associated with an IP |

### Staff Commands

- `/pm notes <player>` – view player notes.
- `/pm notes add <player> <text>` – add a private note.
- `/pm notes read <player> <id>` – read a specific note.
- `/pm notes delete <player> <id>` – request note deletion.
- `/pm tags <player>` – view assigned tags.
- `/pm tags add <player> <tag>` – assign a tag.
- `/pm tags remove <player> <tag>` – remove a tag.

**Note:** Warn and mute actions use the corresponding server commands, so a compatible punishment plugin must provide them. Jail actions require an available jail provider. IP search requires `playermanager.ip-search` and access to the command.

### Individual Permissions

| Permission | Description |
|---|---|
| `playermanager.admin` | Full administrative access (default: OP) |
| `playermanager.gui` | Access the PlayerManager GUI |
| `playermanager.reload` | Reload plugin configuration |
| `playermanager.reset` | Reset GUI search |
| `playermanager.ban` | Ban and temporarily ban players |
| `playermanager.kick` | Kick players |
| `playermanager.warn` | Warn players |
| `playermanager.mute` | Mute players |
| `playermanager.unban` | Unban players |
| `playermanager.teleport` | Teleport to players |
| `playermanager.inventory` | Inspect inventories |
| `playermanager.inventory.edit` | Edit online and offline inventories and Ender Chests |
| `playermanager.jail` | Jail and unjail players |
| `playermanager.gamemode` | Access gamemode management |
| `playermanager.ip-search` | Access IP Search |
| `playermanager.updates` | Receive update notifications |
| `playermanager.notes.view` | View player notes |
| `playermanager.notes.add` | Create player notes |
| `playermanager.notes.delete` | Delete player notes |
| `playermanager.tags.view` | View player tags |
| `playermanager.tags.manage` | Assign and remove player tags |

`playermanager.gui` also grants `playermanager.reset`. The `playermanager.admin` permission grants the individual administrative permissions.

---

## Help with Translations 🌍

Want to help translate **PlayerManager** into your language?

We'd love your contribution!

- 💬 Join our [Discord](https://discord.gg/72mzBTckKC) and check the **#translations** channel.

---

## Get Involved ❤️

This is my **first plugin**, and feedback is always welcome!

- 💬 Join our [Discord](https://discord.gg/72mzBTckKC).
- 🐛 Report bugs or request features via [GitHub Issues](https://github.com/Stepanyaa/PlayerManager/issues).
- ⭐ Support the project on [GitHub](https://github.com/Stepanyaa/PlayerManager).

---
# Русский

## Основные возможности 🚀

### 👥 Управление игроками
- **Продвинутое GUI** – удобный список игроков с поиском, страницами и фильтрами.
- **Поиск игроков** – поиск по нику или UUID.
- **Фильтры** – все игроки, онлайн, офлайн, забаненные и недавно вышедшие.
- **Подробные профили** – UUID, первое появление, время последнего входа и выхода, статус активности и информация о бане.
- **Отслеживание выхода** – сохранение причины выхода, сервера, мира, координат и информации о выходе во время PvP.
- **Сохранение состояния GUI** – запоминает последнее открытое меню, страницу и выбранного игрока после повторного входа.

### ⚡ Действия с игроками
- **Телепортация** – телепортация к игроку или перемещение игрока к администратору.
- **Просмотр инвентаря** – просмотр и редактирование инвентарей игроков.
- **Просмотр Ender Chest** – просмотр и редактирование эндер-сундуков.
- **Редактирование офлайн-инвентарей** – изменения сохраняются и применяются при следующем входе игрока.
- **Управление режимами игры** – изменение игрового режима онлайн-игрока через GUI.
- **IP Search** – поиск аккаунтов, связанных с IP-адресом, и просмотр информации о них.
- **Интеграция с SkinsRestorer** – получение информации о скинах игроков для отображения в профилях при наличии SkinsRestorer.

### 🛡️ Система наказаний
- Постоянные и временные баны.
- Кик игроков.
- Предупреждения и муты через совместимые серверные команды.
- Разбан.
- Настраиваемые причины наказаний и сообщения.
- Автоматическое определение системы банов:
  - LiteBans
  - AdvancedBan
  - LibertyBans
  - BanManager
  - CMI
  - Essentials / EssentialsX
  - Встроенный список банов Bukkit в качестве резервного варианта.

### 🔒 Система тюрем
- Заключение и освобождение игроков через GUI или команды.
- Временное и постоянное заключение.
- История заключений с информацией об администраторе, причине, сроке и используемом провайдере.
- Автоматическое определение провайдера и настраиваемый приоритет.
- Поддерживаемые интеграции:
  - EssentialsX
  - CMI
  - DeluxeJails
  - Jails
  - JailSystem
  - AdvancedBan
  - LiteBans
  - Prison
- Возможность настроить собственные провайдеры тюрем.

### 📝 Инструменты администрации
- **Player Notes** – создание, просмотр и удаление приватных заметок об игроках.
- **Player Tags** – назначение и удаление административных меток.
- Настраиваемые названия, цвета, описания и иконки меток.
- Отдельные GUI-меню и права доступа для сотрудников.

### 🌍 Локализация
- Автоматическое определение языка игрока.
- Семь встроенных языков:
  - Английский (en_us)
  - Русский (ru_ru)
  - Немецкий (de_de)
  - Французский (fr_fr)
  - Турецкий (tr_tr)
  - Польский (pl_pl)
  - Бразильский португальский (pt_br)
- Настраиваемый резервный язык.
- Возможность добавлять собственные языковые файлы.

### 💾 Хранение данных и настройки
- SQLite с автоматическим переходом на YAML, если SQLite недоступен.
- Сохранение снимков инвентарей и данных о скинах.
- Автоматическая очистка записей неактивных игроков.
- Настройка GUI и отдельных административных функций.
- Настраиваемые статусы активности игроков.
- Настройки системы наказаний и тюрем.
- Возможность перезагрузки конфигурации и языковых файлов.

---

## Команды и права ⚙️

**Главная команда:** `/playermanager`, `/pm`

### Основные команды

| Команда | Описание |
|---|---|
| `/pm` | Открыть последнее меню PlayerManager |
| `/pm gui` | Открыть GUI управления игроками |
| `/pm reload` | Перезагрузить конфигурацию и языковые файлы |
| `/pm reset` | Сбросить поисковые фильтры |
| `/pm ban <игрок> [причина]` | Выдать постоянный бан |
| `/pm tempban <игрок> <срок> [причина]` | Выдать временный бан |
| `/pm kick <игрок> [причина]` | Кикнуть онлайн-игрока |
| `/pm warn <игрок> [причина]` | Выдать предупреждение |
| `/pm mute <игрок> [причина]` | Выдать мут |
| `/pm unban <игрок>` | Разбанить игрока |
| `/pm jail <игрок> [тюрьма] [срок] [причина]` | Отправить игрока в тюрьму |
| `/pm unjail <игрок>` | Освободить игрока |
| `/pm teleport <игрок>` | Телепортироваться к игроку |
| `/pm inventory <игрок>` | Просмотреть инвентарь игрока |
| `/pm search-ip <ip>` | Найти аккаунты, связанные с IP |

### Команды сотрудников

- `/pm notes <игрок>` – просмотр заметок игрока.
- `/pm notes add <игрок> <текст>` – добавить приватную заметку.
- `/pm notes read <игрок> <id>` – прочитать конкретную заметку.
- `/pm notes delete <игрок> <id>` – запросить удаление заметки.
- `/pm tags <игрок>` – просмотр меток игрока.
- `/pm tags add <игрок> <метка>` – назначить метку.
- `/pm tags remove <игрок> <метка>` – удалить метку.

**Примечание:** предупреждения и муты используют соответствующие серверные команды, поэтому необходим совместимый плагин наказаний. Для работы тюрем требуется доступный провайдер. Для IP Search нужны `playermanager.ip-search` и доступ к команде.

### Индивидуальные права

| Permission | Описание |
|---|---|
| `playermanager.admin` | Полный административный доступ (по умолчанию: OP) |
| `playermanager.gui` | Доступ к GUI PlayerManager |
| `playermanager.reload` | Перезагрузка конфигурации |
| `playermanager.reset` | Сброс поиска в GUI |
| `playermanager.ban` | Баны и временные баны |
| `playermanager.kick` | Кик игроков |
| `playermanager.warn` | Предупреждения |
| `playermanager.mute` | Муты |
| `playermanager.unban` | Разбан |
| `playermanager.teleport` | Телепортация к игрокам |
| `playermanager.inventory` | Просмотр инвентарей |
| `playermanager.inventory.edit` | Редактирование онлайн- и офлайн-инвентарей и Ender Chest |
| `playermanager.jail` | Заключение и освобождение игроков |
| `playermanager.gamemode` | Доступ к управлению игровыми режимами |
| `playermanager.ip-search` | Доступ к IP Search |
| `playermanager.updates` | Уведомления об обновлениях |
| `playermanager.notes.view` | Просмотр заметок |
| `playermanager.notes.add` | Создание заметок |
| `playermanager.notes.delete` | Удаление заметок |
| `playermanager.tags.view` | Просмотр меток |
| `playermanager.tags.manage` | Назначение и удаление меток |

`playermanager.gui` также предоставляет `playermanager.reset`. Право `playermanager.admin` предоставляет индивидуальные административные права.

---

## Помощь с переводами 🌍

Хотите помочь перевести **PlayerManager** на ваш язык?

Мы будем рады вашей помощи!

- 💬 Вступайте в [Discord](https://discord.gg/72mzBTckKC), канал **#translations**.

---

## Присоединяйся ❤️

Это мой **первый плагин**, поэтому обратная связь всегда важна!

- 💬 Вступай в [Discord](https://discord.gg/72mzBTckKC).
- 🐛 Сообщай об ошибках и предлагай новые функции через [GitHub Issues](https://github.com/Stepanyaa/PlayerManager/issues).
- ⭐ Поддержи проект на [GitHub](https://github.com/Stepanyaa/PlayerManager).

---

[![Linterna Cloud](https://cdn.modrinth.com/data/cached_images/2e65b26f1b83f2186519af89bf42fbd47eca23f4_0.webp)](https://linterna.cloud/)
