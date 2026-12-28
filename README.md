# Recaf

> The modern Java bytecode editor adapted for annoying Minecraft plugins.

This fork builds on Recaf’s Java and Android editing tools with plugin-aware navigation, static bytecode analysis, and side-by-side JAR comparison. [Upstream Recaf by Col-E](https://github.com/Col-E/Recaf)

## What this fork adds

- **Minecraft plugin navigation.** Jump from a plugin’s manifest to lifecycle hooks, event handlers, and commands. Open **Analysis → Minecraft plugin → Plugin navigator** for Bukkit, Spigot, Paper, BungeeCord, and Velocity plugins. The same menu offers security triage for reviewing findings in context. [Minecraft plugin guide](docs/minecraft-plugins.md)
- **Static flow analysis.** Follow possible calls in the plugin execution explorer, trace how inputs influence values and branches, and preview cleanup of dispatcher switches and opaque predicates under **Analysis → Deobfuscation → Simplify control flow**. [Static exploration guide](docs/static-exploration.md)
- **Bytecode investigation.** Inspect embedded JARs, dynamic call sites, string helpers, and obfuscator fingerprints under **Analysis → Bytecode investigation**. Follow a method’s dependencies with a backward slice or open a separate readable workspace with generated aliases. [Bytecode investigation guide](docs/bytecode-investigation.md)
- **Decompiler recovery and source export.** Choose **Automatic** to try CFR with fallback to Vineflower and, where applicable, Procyon. Failed decompilations show bytecode diagnostics in the editor. **Decompile all classes** writes a source ZIP with a report on partial or skipped results. [Decompiler and export guide](docs/minecraft-plugins.md#decompiler-view)
- **JAR comparison and assembler improvements.** Use **File → Compare JARs** to see changes to classes, methods, and resources side by side. Strict mode includes exact JVM string value changes. The assembler adds operand-aware completion, opcode hints, and label renaming.
- **A simpler workspace.** Open files or folders from the welcome screen, reopen recents with their libraries, and filter classes and files at the top of the workspace tree. Use **Ctrl+O** on Windows and Linux or **Cmd+O** on macOS to open a file. Press **Shift** twice to open **Find in workspace**.
- **Built-in MCP server.** Use a compatible client to browse, search, and decompile the current workspace. Recaf exposes the server over stdio or HTTP and lists available tools in its MCP settings. [MCP server guide](docs/mcp.md)

## Get started

Install **Java 25** and download the JAR for your platform. The fork packages Windows x86-64, Linux x86-64, and both Intel and Apple silicon macOS builds. [Fork nightly downloads](https://github.com/Earth1283/Recaf/releases/tag/nightly)

Run `java -jar "path/to/your/recaf.jar"` with the path to the downloaded JAR, then choose **Open file**, **Open folder**, or **Open with libraries**. You can also drop files onto the welcome screen or choose **Try the tutorial**. Build from source to try changes in your local checkout. [Build instructions](#development-setup)

![Recaf workspace](recaf.png)

## Recaf fundamentals

<details>
<summary><strong>Decompile and explore Java applications</strong></summary>
Navigate compiled applications using a familiar, IDE-like interface.

- Switch between configurable Java decompilers including CFR, Procyon, and Vineflower.
    - Each decompiler can be fully configured via the config menu. If you're lost, just use the config window's search bar and type in the name of the decompiler you want to tweak.
- Search for strings, constants, class references, methods, and bytecode instruction patterns.
- Navigate through Java applications like you would with an IDE.
    - Control + left click or press F3 to jump to referenced classes, fields, and methods.
    - Left/Right + Alt to jump between recently visited locations.
    - Everything else is accessible via context-sensitive right click menus.
        - Click on a class? Get shown operations for the class.
        - Click on a method? Get shown operations for the method.
- Both Java and Android applications are treated the same.
</details>

<details>
<summary><strong>Edit Java bytecode with ease from a high or low level</strong></summary>

![Edit via the decompiler](docs/images/edit-source-save.gif)

Make simple edits by just plainly editing decompiled Java source code, save your changes, then export the modified application.

- Missing dependency / library code in the application JAR? Recaf can fill in the blanks for you by analyzing the existing code and generating library skeleton code. The compiler can't tell the difference.
- Encountering issues with decompilation quality making source edits too difficult? Use the bytecode assembler!

![Edit via the assembler](docs/images/edit-bytecode-save.gif)

Recaf's bytecode assembler makes changing low level class files easy. Complex aspects of the file format are abstracted away from you. Helpful tools can assist you even if you're a total bytecode noob. 

- Assembler features:
    - Variable names used in place of variable slots, making code easier to read and reason through.
    - Immediate feedback on syntax errors, improper usage of instructions, etc.
    - Visualize control flow by clicking on a label to see where control-flow instructions lead to.
- Assembler tools:
    - Analysis: See what values are on the stack and in local variables at any point in the method. Click a line and it updates to show what happens at that point in the code.
    - Declared Variables: A table of all variables, how they are used, and single-click navigation to jump between those usages.
    - Java to Bytecode: Write simple Java source code on the left hand side, see the equivalent Java bytecode on the right hand side. You can easily generate complex bytecode from source code, then copy and paste it into the assembler wherever you want.
    - Snippets: Find yourself writing the same debug `println` call all the time? Save it as a snippet and access it any time. Copy and paste ready debug prints are the lifeblood of any programmer desperately debugging some third party code whose authors went the way of the dinosaur.
    </details>

<details>
<summary><strong>Analyze and deobfuscate protected applications</strong></summary>
Recaf offers a host of tools to make working with obfuscated code as easy as possible. Identifier renaming, numeric and string constant encryption, and even control flow obfuscation can all be defeated with ease.

![Obfuscated control flow and string encryption removed, before and after](docs/images/deobfuscation-sample-flow-strings.gif)

- Powerful deobfuscation tools:
    - Generalized Java bytecode transformers for opaque constants, predicates, and more. Pick a set of transformers in the deobfuscation window, preview your changes, and apply to the application when you're satisfied with the results. 
    - Skidfuscator cleanup resolves supported dynamic references, exposes XOR helpers, and identifies native predicate boundaries in Bytecode investigation.
    - Support for mass-renaming obfuscated classes and their members via pattern-driven mapping generators.
    - Want more control over renaming? You can manually rename classes and their members too. You can even export the mappings to a variety of formats for use in other tools when you're done.

- Silent background measures:
    - Specially crafted class files with the intent of crashing reverse engineering tools are automatically patched when opened in Recaf. If you want to control the level of detail for automated patches to be more or less thorough you can change the patch mode in the config.
    - Specially crafted jar/zip files are read as the JVM does, bypassing sneaky tricks that can trick reverse engineering tools into showing the wrong data. Try comparing [some sample jars](https://recaf.coley.software/user/obfuscation/zip.html) to other tools and you can see how other tools get confused where Recaf does not.
    </details>

<details>
<summary><strong>Automate analysis and reverse engineering workflows with scripts and plugins</strong></summary>
Recaf exposes all of its functionality through modular API's. You can write a script to automate a workflow then run it again and again via the CLI.

- For scripts, see [Scripts](https://recaf.coley.software/dev/plugins-and-scripts/scripts.html) in the documentation.
- For CLI usage, see [Running](https://recaf.coley.software/dev/arch/running.html)
- The gist, make the script then use `java -jar recaf.jar --input <app> --script <script.java>`
</details>

## Documentation

- Learn the core editor, configuration, and workspace features in the [upstream user guide](https://recaf.coley.software/user/index.html).
- Read about architecture, scripting, plugins, and APIs in the [upstream developer guide](https://recaf.coley.software/dev/index.html).
- See benchmark workloads and results in the [decompilation measurements](docs/performance-decompilation.md) and [deobfuscation measurements](docs/performance-deobfuscation.md).
- Find community discussion and support on [Recaf Discord](https://discord.gg/Bya5HaA).

## Development Setup

Clone this fork and build with JDK 25.

```sh
git clone https://github.com/Earth1283/Recaf.git
cd Recaf
TARGET_VERSION=25 ./gradlew :recaf-ui:shadowJar
```

On Windows PowerShell, set `$env:TARGET_VERSION = '25'` and run `.\gradlew.bat :recaf-ui:shadowJar`.

The executable JAR is written to `recaf-ui/build/libs/recaf-ui-4.0.0-SNAPSHOT-all.jar`. To run from an IDE, import `build.gradle` with the same JDK and Gradle environment and use `software.coley.recaf.Main` as the main class. [Contributing guide](CONTRIBUTING.md)
