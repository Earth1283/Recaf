# Working with Minecraft plugins

Recaf recognizes Bukkit, Spigot, Paper, BungeeCord, and Velocity plugins. This page covers what it
recognizes, how to give the decompiler the server API a plugin was written against, and how renaming keeps the plugin
loadable.

- [What Recaf recognizes](#what-recaf-recognizes)
- [Attaching the server API](#attaching-the-server-api)
- [Renaming classes safely](#renaming-classes-safely)
- [Navigating a plugin](#navigating-a-plugin)
- [Recovering names in obfuscated plugins](#recovering-names-in-obfuscated-plugins)
- [Security triage](#security-triage)
- [Decompiler view](#decompiler-view)
- [Exporting decompiled sources](#exporting-decompiled-sources)
- [Embedded-JAR readability and bytecode investigation](bytecode-investigation.md)
- [Configuration](#configuration)
- [Limitations](#limitations)
- [For developers](#for-developers)

## What Recaf recognizes

### Manifests

A plugin jar describes itself with a manifest at the root of the jar.

| File               | Platform                 |
|--------------------|--------------------------|
| `plugin.yml`       | Bukkit / Spigot / Paper  |
| `paper-plugin.yml` | Paper                    |
| `bungee.yml`       | BungeeCord and its forks |
| `velocity-plugin.json` | Velocity |

When a workspace contains one of these, the workspace summary shows a **Minecraft plugin** section with the plugin's
name, version, API version, main class (click to open it), bootstrapper and loader classes, and its dependencies.
Embedded jars are checked too.

Manifest parsers limit input size and nesting depth. The YAML parser also limits alias expansion and rejects global
tags. Recaf ignores malformed manifests and ones that exceed those limits.

`api-version` is read exactly as written. An unquoted `api-version: 1.20` is the number `1.2` to a YAML loader, but
Recaf treats it as the text `1.20`, which is what the author meant.

### Entry points

Entry points are listed in the workspace summary and let you jump straight to where a plugin starts running.

| Kind                            | Found when                                                                                                      | Methods                                                          |
|---------------------------------|-----------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------|
| Bukkit plugin initializer       | The class extends `org.bukkit.plugin.java.JavaPlugin`, **or** is the `main` class of `plugin.yml` / `paper-plugin.yml` | `onLoad`, `onEnable`, `onDisable`                                |
| BungeeCord plugin initializer   | The class extends `net.md_5.bungee.api.plugin.Plugin`, **or** is the `main` class of `bungee.yml`               | `onLoad`, `onEnable`, `onDisable` (`()V`)                        |
| Paper plugin bootstrapper / loader | The class implements Paper's `PluginBootstrap` / `PluginLoader`, **or** is named by `bootstrapper:` / `loader:` in `paper-plugin.yml` | `bootstrap`, `createPlugin`, `classloader`                       |
| Velocity plugin initializer     | The `main` class of `velocity-plugin.json`, a `@Plugin` annotation, or a proxy lifecycle event receiver | Methods receiving `ProxyInitializeEvent` or `ProxyReloadEvent` |

The two signals for Bukkit and BungeeCord are independent: either one is enough. That keeps discovery working when
the class hierarchy is incomplete, which is normal because the server API is not inside the plugin jar. If the manifest
names a main class that has none of the lifecycle methods, the class itself is listed.

Paper bootstrappers and loaders run *before* the main plugin class exists, so they are easy to miss when reading a
plugin from `onEnable`.

## Attaching the server API

A plugin jar does not contain the API it uses. Without it, every reference to `org.bukkit...` or
`net.kyori.adventure...` is an unresolved type. Attaching the API adds it to the workspace as a library, so Recaf can
resolve those types.

### Why this matters

- **Decompilation.** The decompiler can check which methods override the server's, restoring annotations such as
  `@Override`, and resolve types it would otherwise have to guess.
- **Renaming.** This is the more important effect. Automatic renaming leaves alone any method that overrides a method
  from a library, but it can only tell if it can see the library. Without the API, `onEnable` looks like any other
  method and would be renamed, which stops the server from calling it. With the API attached it is left alone and the
  plugin's own methods are still renamed.

### How to attach it

Open the plugin. In the workspace summary, under **Minecraft plugin**, press **Attach** next to the API that was
detected, for example *Attach Paper API for 1.21*. Progress and the result are shown below the button.

Nothing is downloaded unless you press the button.

### Which version is chosen

For Bukkit, Spigot, and Paper plugins the **Paper API** is used. It is a superset of the Bukkit and Spigot APIs, so it
covers plugins written for any of them.

The version is picked from the plugin's `api-version`:

1. The newest version in that family is used, so `1.21` gives the newest `1.21.x`. `1.21.0` and `1.21` are the same
   release.
2. Pre-releases (`-rc`, `-pre`) are never chosen.
3. Where several builds of a version exist, a `stable` build is preferred over `beta`, then `alpha`, then the newest
   build number. Both of Paper's version formats are understood: `1.21.4-R0.1-SNAPSHOT` and
   `26.1.2.build.74-stable`.
4. If the family is no longer published (for example `1.16`), the oldest published version newer than it is used.
   These APIs only grow, so it is the closest match.
5. If the plugin does not declare an `api-version`, the newest version is used.

For BungeeCord plugins, which declare no API version, the newest release of the BungeeCord API is used.

### Libraries

The API's own types refer to other libraries, such as Adventure and Guava. By default Recaf also attaches the libraries
the API depends on, so that those types resolve too. Only what is needed to read the API's types is included: compile
scope, non-optional dependencies, with the usual Maven rules for parent POMs, version management, BOM imports, and
exclusions. A library that cannot be handled is skipped and reported, and never stops the API itself being attached.

Large libraries are skipped by default. Paper depends on `fastutil`, which is over 20 MB, and loading it costs memory
and time for very little benefit. The result lists anything that was skipped and why.

### Safety and caching

- Downloads use HTTPS only. Plain HTTP is accepted only for the loopback address, to support a local mirror.
- Each jar is checked against the SHA-1 the repository publishes next to it, and rejected on a mismatch.
- Maven coordinates and file names taken from downloaded files are validated before they are used to build URLs or
  paths, so a hostile file cannot make Recaf read or write outside its cache.
- Files are cached in Recaf's directory under `cache/minecraft-plugin-api`. Each file is only downloaded once. The
  first attach of Paper's API takes around ten seconds, and later ones are quick.
- Attaching again does nothing for libraries that are already present.
- Attaching clears cached decompilation results for the plugin's classes, so what you see next is decompiled with the
  API available.

## Renaming classes safely

The server finds a plugin by looking up the class named in its manifest. If that class is renamed and the manifest is
not, the plugin fails to load. This matters most for obfuscated plugins, where renaming the main class is one of the
first things you do.

After any mapping operation, Recaf updates these top-level keys in the plugin's manifest to match the new class names:
`main`, `bootstrapper`, and `loader`.

- YAML edits preserve comments, ordering, quoting style, and line endings.
- Recaf reformats a Velocity JSON descriptor when it updates the top-level `main` value, preserving the other fields.
- Only top-level keys are changed. An indented `main:` belongs to something else and is left alone.
- Package renames are covered, because they are applied as renames of each class.
- Every update is logged. If a name needs updating but the manifest uses a layout Recaf cannot edit, such as flow-style
  YAML or a multi-line value, nothing is changed and a **warning is logged** naming the key, so that a stale name is
  never left behind unnoticed. Edit it by hand in that case.

## Navigating a plugin

An obfuscator can rename a plugin's own classes and members, but not the server API. The server calls `onEnable` by
name, reads `@EventHandler` annotations at runtime, and the plugin passes plain strings to the API for command names,
config paths, and permission nodes. Recaf reads the plugin's bytecode for those API uses and builds an outline of the
plugin from them, so you can find your way around even when every name is `a`, `b`, or `c`.

### What is found

| Kind                    | Found from                                                                                             |
|-------------------------|--------------------------------------------------------------------------------------------------------|
| Main class, lifecycle   | The manifest, or a class extending `JavaPlugin` / BungeeCord's `Plugin`. Lists `onEnable`, `onDisable`, `onLoad` |
| Commands                | `getCommand("name")`, then `setExecutor(...)` / `setTabCompleter(...)`. BungeeCord `registerCommand`, `CommandMap.register`, and `Command` subclasses passing their name to `super(...)`. Manifest commands without an executor are handled by the main class |
| Listeners               | `registerEvents(listener, plugin)`, classes implementing `Listener`, and classes with `@EventHandler` methods |
| Event handlers          | `@EventHandler` methods (Bukkit and BungeeCord) and Velocity `@Subscribe`, with priority and `ignoreCancelled` |
| Events fired, custom events | `callEvent(new SomeEvent(...))`, and event classes the plugin declares                             |
| Scheduled tasks         | `BukkitScheduler.runTask*` and `schedule*`, `BukkitRunnable.runTask*`, Folia schedulers, BungeeCord's `TaskScheduler`. Lambdas are linked to their method |
| Config paths            | `getString`, `getInt`, `set`, `contains` and the other `ConfigurationSection` methods. Paths read through `getConfigurationSection("a").getString("b")` are joined into `a.b` |
| Permissions             | `hasPermission`, `isPermissionSet`, `setPermission`, `new Permission(...)`, and the manifest's `permissions` |
| Other keys              | Plugin messaging channels, `NamespacedKey`s, metadata keys, and other plugins or Vault services looked up |
| Other types             | `ConfigurationSerializable` (with `@SerializableAs`), inventory holders, PlaceholderAPI expansions, plugin message listeners |

String arguments are followed back to where they come from, so a command name stored in a local variable or a
constant field is still found. Strings that are built at runtime, or decrypted by the obfuscator, are not. Run
Recaf's deobfuscation first if the plugin encrypts its strings.

Classes from libraries that plugins commonly bundle, such as bStats and HikariCP, are ignored. This can be turned off in
the configuration.

### The plugin navigator

Open it with **Analysis → Minecraft plugin → Plugin navigator**, or the button in the workspace summary. It opens as a
tab with the editor tabs, as the security triage and name recovery do, and shows the plugin's structure grouped into
sections for plugin entry points, commands, events, listeners, tasks, config paths, permissions, and the other keys and
types listed above.
Every section and group shows how many entries it holds.

Sections start expanded. Their groups start expanded too, unless a section has more than 12 of them, in which case they
start collapsed so a large plugin stays readable. While a search is active, everything that matches is expanded.
Expanding or collapsing a group, and the selected entry, are kept when the outline refreshes.

- Type in the search field to filter. Every word must match, and matching covers the kind of entry, its key, and where
  it is, so `permission admin`, `PlayerJoin`, or `max-homes` all work.
- Double-click an entry, or press Enter, to open the code. Right-click it for the usual class or method menu.
- Bukkit, Paper and BungeeCord entry points include inherited lifecycle methods from the plugin JAR. If the manifest
  main class is a thin loader, open `onLoad()`, `onEnable()` or `onDisable()` under that class to jump to the
  superclass that declares the callback.
- Entries such as *Registered in* and *Scheduled in* jump to the other end: where a listener is registered, or where a
  task is scheduled.
- Commands and permissions that the manifest declares but the code never uses are listed as such.
- Commands whose name could not be read from the code are grouped as *Name not found in code*. Their executor or
  completer is registered through code the navigator cannot follow, such as a command framework or a name built at
  runtime.
- The buttons next to the search field open name recovery and the security triage, re-index the plugin, and open the
  settings.
- The outline refreshes by itself after classes change, for example after renaming.

### Quick navigation

Press **Ctrl+Shift+G** to open quick navigation on its **Plugin** tab, and jump straight to an event handler, command,
permission, config path, or task by typing part of it. Plugin entries also appear in the **All** tab. The shortcut can
be changed in the keybinding settings.

### In the editor

Right-click a class, method, or field, including in decompiled code, for a **Minecraft plugin** submenu:

| On                                      | Shows                                                                           |
|-----------------------------------------|---------------------------------------------------------------------------------|
| An event class                          | All handlers of the event, and where it is fired                                |
| An event handler                        | The event class, other handlers of the same event, and where the event is fired |
| A listener, executor, completer or task | Where it is registered or scheduled                                             |
| A method that registers or schedules    | What it registers or schedules                                                  |
| A method using a config path, permission or other key | Every other place the same key is used                            |
| A field holding a key or a config value | Every place the key is used                                                     |

Every submenu ends with **Show in plugin navigator**, which opens the navigator filtered to that item.

## Recovering names in obfuscated plugins

**Mappings → Recover Minecraft plugin names** suggests meaningful names for the plugin's classes, fields, methods,
and variables, based on what the navigator finds. It opens as a tab with the editor tabs, and is brought to the front
if it is already open. Nothing is renamed until you choose to apply.

### What names are suggested

| Target    | Example                     | Based on                                                                    |
|-----------|-----------------------------|-----------------------------------------------------------------------------|
| Class     | `HomesPlugin`               | The main class, named after the plugin in the manifest. Bootstrappers and loaders likewise |
| Class     | `HomeCommand`               | The executor of `/home`. Tab completers become `...TabCompleter`             |
| Class     | `PlayerListener`, `PlayerJoinListener` | The events a listener handles: one event, or the common category of several |
| Class     | `RepeatingTask`             | How the task is scheduled (`runTaskTimer`, `runTaskLater`, async)           |
| Class     | `CustomPlayerEvent`, `HomeData`, `ShopExpansion` | Custom events, `@SerializableAs("...")`, PlaceholderAPI identifiers |
| Field     | `maxHomes`                  | Assigned from `config.getInt("settings.max-homes")`                          |
| Field     | `homeCountKey`              | Assigned `new NamespacedKey(plugin, "home_count")`                           |
| Field     | `PERMISSION_ADMIN`          | A constant passed to `hasPermission`. Config path, channel and other key constants likewise |
| Field     | `plugin`, `config`, `playerListener`, `players` | The field's type: API types, renamed plugin classes, and collections of them |
| Field     | `instance`                  | A static field holding its own class                                        |
| Method    | `onPlayerJoin`              | The event an `@EventHandler` receives                                       |
| Method    | `getMaxHomes`, `setPrefix`, `isEnabled`, `getInstance` | Methods that only get or set a field, named after the field |
| Method    | `getPrefix`                 | Returns `config.getString("messages.prefix")`                                |
| Method    | `registerListeners`, `registerCommands`, `startTasks`, `loadConfig`, `setupEconomy` | What the method does with the API |
| Variable  | `event`, `sender`, `args`   | Event handler and command method parameters, and the variable's type or config path |

Variables can only be renamed when the plugin still has variable debug information.

Methods the server calls by name, such as `onEnable` or `onCommand`, are never renamed. When the API is attached,
neither is any other method that overrides the API. Methods are renamed across their whole class hierarchy, so
overrides keep matching.

### Choosing what to apply

Each suggestion shows the current name, the new name, the kind of clue it is based on, a confidence from 0 to 100, and
the reason in words, such as *Value of config path 'settings.max-homes' (getInt)*.

- Suggestions for names that look obfuscated, with a confidence of at least 50, are selected to begin with.
- When several fields of one class would get the same name from their type, such as nine fields of one type that become
  `player` to `player9`, the number says nothing about what each field is for. Those suggestions
  get a confidence of 40, so none of them is selected to begin with. A single field of a type in a class is unaffected.
- Hover over a reason to read it in full when the column is too narrow.
- **Only obfuscated names** hides suggestions for names that already look like a person wrote them.
- Filter by kind of target and by clue, and search across names and reasons.
- Edit a new name by double-clicking it. Editing a name selects it.
- Double-click any other part of a row to open the code it is about.
- **Apply selected** applies the selection through Recaf's normal mapping process, so the manifest is updated and the
  mappings can be exported like any others. A suggestion that would clash with an existing name, or is not a valid
  name, is skipped and logged. Afterwards the list shows what is left to suggest.

Names are chosen so they do not collide with each other or with existing names: a second `HomeCommand` in the same
package becomes `HomeCommand2`.

## Security triage

**Analysis → Minecraft plugin → Security triage**, or the button in the workspace summary, reads the plugin's bytecode
for behavior worth checking before you run it on a server. The summary shows the result at the top of its **Minecraft
plugin** section, and opens the triage when you click it. The triage opens as a tab with the editor tabs and only reads
the plugin's classes and files.

### What is found

Findings have a severity. Single uses of an API are reported at the severity of the API alone, because most have
legitimate uses:

| Severity | Examples                                                                                                     |
|----------|--------------------------------------------------------------------------------------------------------------|
| High     | Runs a program, defines classes from raw bytes, evaluates scripts, loads native code, grants operator, runs a permission command such as `lp user ... permission set` written into the code, grants `*`, a Discord or Telegram webhook, a paste site, a tunnel, or a public IP address in a URL, a class file or a native library hidden in a file with another name |
| Medium   | Creates a class loader, listens for connections, reaches the plugins folder itself or jars in it, names a sensitive file such as `server.properties` or `ops.json`, checks for a specific player's name or UUID, stops the server, disables another plugin, uses `Unsafe`, a jar or ZIP hidden in a file with another name, a native library shipped in the jar |
| Low      | Network connections, URLs, file writes and deletes, console commands, reflection, Base64 and decryption, classes generated with ASM, large files of random-looking bytes |

What raises a finding to **critical** is a combination that is rarely legitimate:

| Critical finding                       | Found when                                                                                  |
|----------------------------------------|---------------------------------------------------------------------------------------------|
| Runs hidden code                       | A class decodes or decrypts data and defines classes                                        |
| Runs downloaded code                   | A class connects to the network and defines classes or evaluates scripts. Also when anywhere in the jar classes are defined and a paste site, webhook or public IP is contacted, since loaders often download in one class and define in another |
| Runs a downloaded program              | A class connects to the network and runs programs                                           |
| Rewrites jars in the plugins folder    | A class reaches the plugins folder and writes jar or zip files, which is how plugin malware spreads |
| Chat-triggered backdoor                | A chat or command handler can grant operator, run programs, or load code, directly or through what it calls, schedules, or passes as a lambda |
| Backdoor for a specific player         | A method checks for a player written into the code and grants permissions or runs commands  |
| Loads a hidden file as code            | A class names a file in the jar that was flagged above, by its path or its bare file name, and the same class turns bytes into code (defines classes, creates a class loader, uses instrumentation) or, for native files, loads a native library |

Some combinations are reported as high or medium instead: downloading and defining classes in different classes with
no suspicious host (high), downloading files into the plugins folder, as auto-updaters do (high), and downloading jars
and loading them with a class loader, as many plugins do for database drivers (medium, with the hosts named).

### Files that are not classes

The files in the jar are checked by their content, not their name. A class file with a name like `data/logo.dat`, a
ZIP or jar that is not named like an archive, and a native library or program (ELF, PE or Mach-O) are reported. Native
files under their usual extensions (`.so`, `.dll`, `.dylib`, `.jnilib`, `.exe`) are medium, as most database drivers
ship some; under any other name they are high. Large files of random-looking bytes that are not a known compressed or
media format are reported as low, since an encrypted payload looks like that. Plugin manifests, signatures and Maven
metadata are never reported. When a class contains a string that is exactly the path or file name of a flagged file,
the finding names that class or method, so you can see who reads it. Findings in files have no code of their own;
double-click opens the file.

### Reading the results

- The list on the left groups findings by severity, then by what was found. Select an entry, with the mouse or the arrow
  keys, and the panel on the right explains it: why the rule matters, where the finding is, what was used, and the jar
  it is in when it is in an embedded one. Combined findings list the findings they are made of as evidence, and each
  one opens its code when clicked. **Open in editor** does what double-click does, and **Copy** puts a plain-text
  summary of the finding on the clipboard.
- Below the explanation is the decompiled code of the finding's class, read-only, with the line of the finding selected.
  It follows the selection after a short pause, so moving through the list stays fast. Findings about files that are
  not classes have no code to show.
- Double-click a finding, or press Enter, to open the code in the editor. The line the finding is about is selected,
  not the whole method. Decompiled line numbers do not match the bytecode, so the line is found by searching the method
  for what was reported, such as the call or the URL. When it cannot be found, for example because a URL is kept in a
  constant, the whole method is selected. Right-click for the usual class or method menu.
- Search across what was found, class names, URLs and commands, and filter by severity.
- The scope next to the search field chooses **Plugin code**, **Bundled libraries**, or **Everything**. It starts on
  **Plugin code**. The list, the counts of each group, and the status line ("12 of 34 findings shown") always describe
  the current scope, search and severity filter, so they add up to what is listed. In **Everything**, findings in
  libraries come after the plugin's own and are marked **bundled library**.
- Findings in libraries that plugins commonly bundle, such as database drivers, are usually the library's own behavior,
  which is why they are left out of the default scope. They are not dropped, because malware also hides in packages
  named after libraries. When the scope hides high or critical findings, a notice under the headline says how many,
  such as "6 High in bundled libraries are hidden", with a link that switches to **Everything**. The same notice appears
  when the plugin's own code has no findings but its libraries do. A search that matches nothing in the scope says
  how many matches it has in the other one. The headline counts the plugin's own findings, and mentions serious findings
  in bundled libraries separately.
- Jars inside the plugin are scanned too, since some plugins keep their real code in a nested jar and load it at
  runtime. Their findings are marked with the jar they are in.
- The scope, the severity filter and the position of the divider stay as you set them when the list refreshes after
  classes change. The selected finding and the groups you expanded stay as well, as long as the same finding is found
  again.
- When an obfuscator encrypts the strings, its decryption routine appears in every class. These are reported once,
  with a warning that URLs, commands and paths in those classes are not visible. Run string deobfuscation and scan
  again.

### What it does not see

This is static triage. Code that is downloaded later, behavior behind reflection with encrypted names, and anything in
native code are not visible, so a report with no findings is not proof that a plugin is safe. Combinations are looked
for within a class and its nested classes, and for the "runs downloaded code" case within the whole jar. Files are
recognized by their header and size only: a payload that is hidden inside another format, such as appended to an image,
or that is encoded as text (Base64, for example) instead of random-looking bytes, is not found unless a class that
decodes it is. The file a class reads is matched by name only when the name is written out in the code, so a path that
is computed at runtime is not tied to its file. Files larger than 64 MB are skipped.

Not everything reported is malicious. On a corpus of real plugins, the critical findings were a loader that downloads
its plugin from an address kept on a paste site and defines it in memory, and a world generator that downloads Gradle
and runs it to build world packs. Both do what the finding says. Whether that is acceptable is your call.

## Decompiler view

Recaf automatically simplifies repeated self-assignments such as `this = this;` and reconnects expressions
split across temporary variables. In methods with repeated copies or a recognized constant XOR test, it can
also put shuffled blocks back in control-flow order and collapse identical branch paths. This helps both
CFR and Vineflower follow the same command arguments through a method. The repair works on temporary class
bytes in the editor and source export. The workspace and exported JAR keep the original bytecode.

To compare with the original variable layout, turn off **Simplify redundant temporary variables** in the
decompiler settings. **Wrap long byte arrays into compact rows** controls the layout of long decimal byte
initializers. Their values stay unchanged. Both settings are on by default.

Use **Clean view** in the lower-right corner of a JVM editor to read a simplified copy of the current class.
Save or undo pending edits first. The toggle applies only to this tab. Switch it off to return to the editable
source. The class in the workspace and the exported JAR stay unchanged.

The preview strips discarded arithmetic, including integer rotations, and removes catches that only rethrow
the same exception, including through a local identity helper. It then simplifies dispatchers and constant
branches within a work budget. Calls with unknown effects, integer division and catches that could expose
a different handler are kept. Large methods can receive only the arithmetic cleanup.

For some string switches, ColdSpot can recover labels that a helper builds from a byte array. Recaf checks
the decoded text against the corresponding hash key and keeps the original equality tests, including collision
checks. Folding the case numbers lets CFR show string labels instead of two numeric switches.

To apply the same cleanup across the workspace, choose **Analysis → Deobfuscation → Clean obfuscated plugin** and apply
the preset. It includes **Clean view control flow** along with broader transformations such as helper
inlining and unused method removal. Open the resulting classes with **Clean view** off to inspect the
applied changes. Export to a separate JAR to keep the original file.

The status beside the toggle counts methods changed in the temporary bytecode. A decompiler may already hide some of those
changes. Recaf can show the standard source when cleanup has no effect or the standard source has fewer
diagnostics. For encrypted strings, see [Deobfuscated copy](#deobfuscated-copy).

Select **Automatic** in the decompiler selector to try CFR first. When CFR fails or returns partial source, Recaf
can try Vineflower and then Procyon if Procyon is configured to output Java. Recaf uses the first complete result.
If no attempt returns complete source, Recaf keeps the first usable partial source and its diagnostics. When a
class has an unusually large method and partial source is already available, Automatic keeps it without trying
another engine. You can also select **Automatic** in **Decompile all classes**.

With CFR's default Unicode setting, chat formatting codes such as `§` and messages such as `登录系统已启用`
appear directly in string and character literals. Invisible formatting controls still appear as escapes.

Decompiled plugin code can show what Recaf has learned about the plugin. Everything here only changes what the
decompiler is given and what it prints. The classes in the workspace are never changed. The switches are in the
workspace summary under **Decompiler view**, and in the settings under **Minecraft plugin decompiler view**.

| Switch                                            | Default | What it does                                                                                           |
|---------------------------------------------------|---------|--------------------------------------------------------------------------------------------------------|
| Comment what the plugin API is used for           | on      | A comment above each class, method or field the navigator found something in, such as `Event handler: PlayerJoinEvent (priority HIGH)` or `Command executor: home` |
| Comment security findings                         | on      | A `SECURITY HIGH: ...` comment where the security triage found something of medium severity or higher |
| Name parameters of methods that have no variable names | on | Gives parameters names such as `event`, `sender`, `args` or `player` when the class has no variable table |
| Decompile a deobfuscated copy of each class       | off     | Decompiles a transformed copy of each class instead of the class itself                                |

Classes nested in the decompiled class, such as inner classes and anonymous classes, get the same treatment, because
the decompilers print them inside the class that contains them.

Comments for members that print no declaration of their own, such as static initializers and lambda bodies, are moved
to the class and name the member, for example `<clinit>: Config path: settings.x`.

Parameter names come from what the server calls the method with (`onCommand`, `onTabComplete`, `execute`), `event` for
event handlers, and otherwise from the type of the parameter. Recaf leaves existing variable names alone.
Copying a parameter straight back into its own slot keeps the suggested name. Assigning another value to
the slot prevents naming it because optimized code sometimes reuses it for something else.

The comments use the plugin index and the last security report. Decompiling never waits for either and never starts a
scan. If a class is decompiled before they are ready, it is decompiled again when they are, and classes that are open
refresh by themselves. Open the workspace summary or the security triage to make sure a report exists.

### Deobfuscated copy

When strings are encrypted, the security triage offers **Decompile a deobfuscated view**, as a way to try. Turning it on runs a fixed
set of transformers once over the whole plugin in the background, and then decompiles the transformed copy of each class
that they changed. The set makes code easier to read without renaming or restructuring: inlining constants and
call results, folding opaque predicates and constants, removing dead code, and the cleanup transformers for ZKM and
DashO. Transformers that rename things, or change method signatures, are not included.

- It can take a long time. Measured on real plugins: about 11 seconds for 405 classes, but over a minute for 800
  classes and nearly a minute for a 108-class plugin whose obfuscator made the evaluator work hard. It runs in the
  background and stops if you turn the switch off. The summary shows progress and the number of classes changed.
- It does not decrypt every scheme. It folds constants and inlines the results of calls that the evaluator can work out,
  which recovered some strings in one encrypted plugin and almost none in another. If strings stay encrypted, the
  deobfuscation windows with a transformer chosen for that obfuscator work better.
- A copy is only used for the exact class it was made from. If the class is replaced, for example by renaming, it is
  decompiled as it is. Turn the switch off and on again to rebuild the copies.
- The transformers read and rewrite bytecode. A few of them work out values by interpreting the plugin's methods in
  Recaf's own evaluator, such as decrypting a string. The plugin's classes are never loaded into the JVM or run.

## Exporting decompiled sources

**Decompile all classes** streams the selected classes into a ZIP. Export workers have their own queue, and the
per-class timeout starts when a worker picks up the class. Opening a class in the editor uses a separate queue.

When some classes are skipped or written with decompiler diagnostics, the export dialog reports the counts and
`recaf-decompile-report.txt` inside the ZIP identifies the affected classes. Recaf publishes the ZIP after it
has finished writing it. If no sources are produced, any existing archive at that path is preserved.

## Configuration

Settings for the API attachment are under the analysis services as **Minecraft plugin API**.

| Key                       | Default | Meaning                                                              |
|---------------------------|---------|----------------------------------------------------------------------|
| `include-dependencies`    | `true`  | Also attach the libraries the API depends on                         |
| `max-dependencies`        | `80`    | Most libraries to attach alongside the API                           |
| `max-dependency-size-mb`  | `8`     | Libraries larger than this are skipped                               |
| `max-api-size-mb`         | `64`    | Largest API jar that will be accepted                                |

Settings for the navigator and name recovery are under the analysis services as **Minecraft plugin semantics**.

| Key                       | Default | Meaning                                                              |
|---------------------------|---------|----------------------------------------------------------------------|
| `skip-shaded-libraries`   | `true`  | Ignore classes of commonly bundled libraries, such as bStats         |

Settings for the security triage are under the analysis services as **Minecraft plugin security**.

| Key                       | Default | Meaning                                                              |
|---------------------------|---------|----------------------------------------------------------------------|
| `skip-bundled-libraries`  | `false` | Do not scan classes of commonly bundled libraries                    |

Settings for the decompiler view are under the analysis services as **Minecraft plugin decompiler view**.

| Key                    | Default | Meaning                                                                  |
|------------------------|---------|--------------------------------------------------------------------------|
| `annotate-structure`   | `true`  | Comment what the plugin API is used for                                  |
| `annotate-security`    | `true`  | Comment security findings                                                |
| `name-parameters`      | `true`  | Name parameters of methods that have no variable names                   |
| `deobfuscated-view`    | `false` | Decompile a deobfuscated copy of each class                              |
| `max-notes-per-member` | `6`     | Most comment lines per class, method or field. Extra lines become a count |
| `deobfuscation-passes` | `2`     | Times to repeat the transformers when building the deobfuscated copies   |

The gear button in the workspace summary, the navigator, name recovery, and the security triage opens the settings
filtered to these pages. **Ctrl+,** (**Cmd+,** on macOS) opens the settings from anywhere.

The quick navigation shortcut is `quicknav-plugin` in the keybinding settings, and the settings shortcut is `settings`.

## Limitations

- Attach the Velocity API manually as a workspace library.
- Spigot's own API and older Paper APIs that are no longer published are not separate choices. The Paper API is used
  for all Bukkit-family plugins.
- Plugins that use server internals (NMS) refer to code that is not in any API jar. Attaching the API does not make
  those types resolve, and the right mappings for them are separate.
- Manifest updates after renaming cover `main`, `bootstrapper`, and `loader`. Class names that appear elsewhere in a
  manifest are not updated.
- The navigator and name recovery read string arguments that are constants. Strings built at runtime or decrypted by
  the obfuscator are not seen, so run string deobfuscation first.
- Code that wraps the API in the plugin's own helpers, such as a custom config wrapper or command framework, is only
  partly understood. The API calls inside the helper are found, but not what each caller passes to it.
- Variables are only renamed when the plugin still has variable debug information. Most obfuscators remove it, in
  which case the decompiler's own variable names are kept.
- Suggested names are a starting point. Generic names such as `CommandHandler`, `EventListener`, or `MenuHolder` have
  low confidence and are not selected unless you choose them.

## For developers

The code lives in `software.coley.recaf.services.analysis.plugin` (manifests and rename safety) and
`software.coley.recaf.services.analysis.plugin.api` (attaching the API). Entry point discovery is in
`software.coley.recaf.services.analysis.entry`, and the UI is `MinecraftPluginSummarizer`.

| Class                                 | Role                                                                                         |
|---------------------------------------|----------------------------------------------------------------------------------------------|
| `MinecraftPluginManifestParser`       | Parses a manifest into a `MinecraftPluginManifest`                                           |
| `MinecraftPluginAnalysisService`      | Finds manifests in a workspace resource, or recursively in its embedded resources            |
| `MinecraftPluginManifestRewriter`     | Pure text function that applies class renames to a manifest                                  |
| `MinecraftPluginMappingListener`      | Runs the rewriter after mappings are applied and updates the workspace                       |
| `MinecraftPluginApiService`           | `detectRequests` finds what to attach. `attach` downloads and adds it. Blocks, so call it off the UI thread |
| `PaperApiVersionSelector`             | Pure version selection logic                                                                 |
| `MavenRepositoryClient`               | Reads versions and files from Maven repositories, with caching and checksum checks           |
| `MavenDependencyResolver`             | Small best-effort dependency resolver                                                        |
| `PluginApiFetcher`                    | The only point that touches the network. Replace it to test without one                      |

The navigator and name recovery live in `software.coley.recaf.services.analysis.plugin.semantic`. The UI is in
`software.coley.recaf.ui.pane.plugin`.

| Class                                 | Role                                                                                         |
|---------------------------------------|----------------------------------------------------------------------------------------------|
| `PluginSemanticService`               | Entry point. Caches the index of the current workspace, suggests names, and turns chosen suggestions into mappings |
| `PluginIndexer`                       | Reads bytecode into a `PluginIndex`. Add new API patterns in `handleCall`                    |
| `MethodFlow`                          | Follows a value back to the instruction that created it, through locals, `DUP`, casts and `Objects.requireNonNull` |
| `PluginIndex`, `PluginElement`        | Searchable result. Each element has a kind, a key, a location, and an optional related location |
| `NamingFacts`                         | Facts only used for naming: values flowing into fields, constant keys, accessors, method behaviors |
| `SemanticNameSuggester`               | Picks names from the index. Classes first, then fields, methods, and variables, so each can use the names before it |
| `NameHeuristics`                      | Decides whether a name looks obfuscated, and converts text to Java names                     |
| `PluginNavigation` (UI)               | Resolves index locations to paths, opens the navigator, name recovery and security triage tabs |
| `PluginContextMenuAdapter` (UI)       | Adds the plugin submenu to class, method and field context menus                             |

The security triage lives in `software.coley.recaf.services.analysis.plugin.security`. The UI is `PluginSecurityPane`.

| Class                                 | Role                                                                                         |
|---------------------------------------|----------------------------------------------------------------------------------------------|
| `PluginSecurityScanner`               | Reads bytecode into a `PluginSecurityReport`. Add API patterns in `handleCall` and `handleNew`, combinations in `combineWithinClasses`, `combineAcrossClasses` and `findBackdoors` |
| `SecurityRule`                        | What is reported, with its severity and category. Each rule has a title and a tip in the translations, `mcplugin.security.rule.<id>` |
| `PluginSecurityService`               | Scans the current workspace off the UI thread, caching the report until the plugin's classes change |

`PluginSecurityScannerTest` compiles small backdoors, loaders and an ordinary plugin with javac, and checks that the
backdoors are critical and the ordinary plugin stays low. Rules were calibrated against a corpus of real plugins:
wrappers that only forward `setOp` or `defineClass`, classes generated with ASM, placeholder webhook URLs in default
configs, and relocated database drivers each have a test that keeps them from being over-reported.

The decompiler view lives in `software.coley.recaf.services.analysis.plugin.view`. The UI is `PluginViewControls` and
`PluginViewRefresher`.

| Class                                 | Role                                                                                         |
|---------------------------------------|----------------------------------------------------------------------------------------------|
| `PluginViewService`                   | Registers the decompiler filters, drops cached decompilations when an input changes, and builds the deobfuscated copies |
| `PluginNotes`                         | Comment lines for one class, from the plugin index and the security report                   |
| `PluginViewVisitor`                   | One ASM pass that adds parameter names and note annotations. Methods it does not touch are copied as they are |
| `NoteMarker`                          | Carries note text through a decompiler as an annotation, and turns it into a block comment afterwards. Treats the text as hostile, and the annotation name carries a random per-process value so text in the plugin cannot pass as a marker |
| `DeobfuscatedView`                    | The transformed copies, keyed by the exact class they were made from                         |

The bytecode filter is registered first, with `DecompilerManager.addJvmBytecodeFilterFirst`, so it can swap in a
deobfuscated copy before the comment filter and others see the class. It is also registered with
`DecompilerManager.addNestedClassFilter`, which the three decompilers apply to the classes nested in the class they
decompile. They read other classes the decompiled class refers to as they are, since those are not printed. Filters only read results that are already
cached (`getCachedIndex`, `getCachedReport`) and never wait on one. The parameter names reuse the tables of
`SemanticNameSuggester` through `parameterNames`.

`PluginSemanticServiceTest` compiles a small stand-in for the Bukkit API and an obfuscated plugin with javac
(`ObfuscatedPluginFixture`), then checks what is indexed, what names are suggested, and that applying them leaves a
working plugin.

To support another entry point, implement `EntryPointDiscovery` as a CDI bean; it is picked up automatically.
To support another API, add a constant to `PluginApiTarget` with its repositories and a version selector, and map a
platform to it in `PluginApiTarget.forPlatform`.

Tests in `recaf-core` under the same packages show typical use. `MinecraftPluginApiService` is tested against an
in-memory repository (`FakeMavenRepository`), and `MinecraftPluginApiMappingTest` demonstrates the renaming effect
described above.
