# Kotlin Compiler DevKit

![JetBrains Team project](http://jb.gg/badges/team.svg)
[![Version](https://img.shields.io/jetbrains/plugin/v/27616.svg)](https://plugins.jetbrains.com/plugin/27616)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/27616.svg)](https://plugins.jetbrains.com/plugin/27616)

<!-- Plugin description -->

This plugin enhances the development experience when working with compiler tests in
the [Kotlin](https://github.com/JetBrains/kotlin) project or Kotlin compiler plugins.

## Setup

The plugin enhances the editor for `.kt` files located in directories specified in the plugin settings. These settings
are stored per project in `.idea/kotlinTestDataPluginTestDataPaths.xml`.

![Settings](pic/settings.png)

The plugin identifies related test files using the following convention: for a test file named `someName.kt`, all files
that begin with `someName.` are considered related and can be opened next to it in a split.
You can configure the plugin to search for related files in additional locations beyond the test file's directory.
This feature is particularly useful when working with Kotlin/JS tests, where you might want to view generated code
alongside the test file.

The plugin identifies test methods for the opened file using these rules:

1. For a test file named `someName.kt`, the corresponding test method should be named `testSomeName` and marked with a
   test annotation (e.g., `@Test` from JUnit)
2. The test method must be annotated with `@org.jetbrains.kotlin.test.TestMetadata`, with the filename as its argument:
   `@TestMetadata("someName.kt")`
3. The class containing the test method must also be annotated with `@TestMetadata`, where the argument specifies the
   path to the directory containing `someName.kt`

The plugin scans your project for methods meeting these conditions and adds run configuration buttons to the editor
toolbar.

## Features
### Test Data Editor

![Test Data Editor](pic/splitEditor.png)

When opening a test data file, the special editor can be opened using the tabs in the bottom left (1).

It allows opening a related file in a split view in addition to the main file: choose it under "Related Files" in the
toolbar. Above each side of the split there is a header with the suffix of its file. The header of the related file also
lets you switch to another related file, open a diff between the two files, change the orientation of the split and close
it. The chosen kind of file, e.g. `.ll.kt`, is also opened for other tests that have one, until you close the split.

In the top right, a toolbar (3) can be found that offers the following features:

- Selecting a test runner
- Running or debugging the test using the selected runner
- Going to a runner source
- Running the test with all runners
- Reloading test runners
- Regenerating test runners (will run the `generateTests` Gradle task or an optimized set of tasks for diagnostic tests)
- Running one or all test runners and applying diffs (see Apply Diffs), optionally after regenerating tests
- Create a reproducer commit (see "Create Reproducer Commit")

### Run Tests from Various Menus

![Context Menu](pic/context_menu.png)

Using the context menu of **one or multiple files or directories** containing test data files
(e.g. in the Project tool window, in breadcrumbs, in VCS), you can run or debug the test(s) using one or all test runners (1).

In the commit tool window, an action (2) is available to run all tests on all modified test data files.
The same action in the toolbar of the Git log's changed files panel runs all tests on all test data files changed in the
selected commits.

### Apply Diffs

![Apply Diffs](pic/apply_diffs.png)

When tests fail with assertion errors related to files, the diffs can be applied using the context menu in the test
tool window. It works on individual tests, groups of tests or all tests.

### Create Reproducer Commit

![Create Reproducer](pic/create-reproducer.png)

This action will

- prompt you for a ticket number
- generate tests
- rerun tests until they are green
- apply diffs
- commit changes with the commit message 

> \[Tests] Reproduce #KT-XXX

If tests fail without a diff or applying diffs leads to a conflict, it will ask you to resolve the problems before
continuing.

This action is also available in the three dots menu in the editor.

### Running Tests from Arbitrary Modules

The plugin adds a Run Anything provider that introduces a command `testGlobally`.
It accepts a sequence of test filters, finds the relevant modules and then calls their `:test` Gradle tasks with the
relevant filters.

The syntax is: `testGlobally [--tests <pattern>]*`.
For example: `testGlobally --tests 'a.b.Test$Sub.testSomething' --tests a.b.*`.

There's a limitation, though: the packages must be fully specified, and only their initial part that doesn't contain
wildcards will be considered for searching for the relevant modules.
Also note that specifying a filter without a package (`--tests SomeTestGenerated`) will result in all modules with test
source sets being called via `:test`.
The algorithm searches for the relevant module by comparing the package with the directory structure, and the empty package 
represents the source set root which is always present for every source set.

### Copying Test Data without Metadata

![Copy without metadata](pic/copy_without_metadata.png)

This action will copy the selected testdata text in the editor with stripped metadata: 
diagnostics and tags like `<caret>`, `<expr>`, `<selection>`. You can also assign a custom shortcut to this action.

### Rebasing and Checkout on Green `master` Commit

> **Note:** Requires the bundled Git plugin to be enabled.

![Green master actions](pic/green_master_actions.png)

#### Rebase onto the Latest Green `master`

Rebases the current branch onto the latest successfully built commit from `master`.
All pending local changes are automatically stashed.

#### Reset to the Latest Green Commit

Resets the `master` branch to the latest successfully built commit.
Doesn't modify or change the current branch.

### Test Federation Gutter Icons

Tagged JUnit Jupiter test classes and functions get a gutter icon that indicates when the test is run. Smoke and
contract tests get a shield because they guard correctness before merging. Nightly tests get a sleeping moon because
their check is deferred:

- **Nightly** (`@Tag("nightly")`, e.g. `@NightlyTest`): skipped in remote and safe-merge runs; runs in nightly builds
  and, by default, in local Gradle runs
- **Smoke** (`@Tag("smoke")`, e.g. `@MustRunAlways`): required regardless of what changed
- **Contract** (`@Tag("contract:<Domain>")`, e.g. `@MustRunOnChangesIn…`): required when the given domain changes

Tags are also picked up from composed annotations, base classes and `@Nested` parent classes. If a test has several
kinds of tags, only one icon is shown: nightly takes priority over smoke, and smoke over contract. Tests in a tagged
class get the icon too. Click the icon to see a popup that lists every reason the test runs.

To hide the icons, uncheck "Show Test Federation icons in the gutter" in the plugin settings, or right-click an icon and
choose "Hide Test Federation icons in this project".

Conflicting schedules are reported as warnings: contract tags on a smoke test are redundant, and a nightly tag skips the
smoke or contract schedule before merging. Suppress them with `@Suppress("TestFederationRedundantContract")` or
`@Suppress("TestFederationNightlyConflict")` (also offered via Alt+Enter), or disable the inspections in the settings.

### Kotlin PRs & Builds Tool Window

> **Note:** Requires the bundled Git plugin and the
> [TeamCity CLI](https://www.jetbrains.com/help/teamcity/teamcity-cli-get-started.html) (`teamcity` 1.6.1 or newer).

The "Kotlin PRs & Builds" tool window launches and follows the aggregate TeamCity test run (the same run as a GitHub
`/dry-run`):

- **Launch Test Run** runs the checked out branch; right-click any branch to run it instead.
- Builds show their status, test counts and elapsed time; failed tests can be expanded and navigated to.
- The newest TeamCity runs of the checked out branch and of the branches with an open or merged pull request are fetched
  automatically, including
  safe merges — shown with dedicated safe-merge icons (dry runs say so in the icon, row and tooltip) and following
  the aggregate gate they launched. The refresh button itself turns into a spinner while fetching, and a status
  line under the tree explains the outcome. Any branch can also be fetched on demand from its context menu
  ("Refresh Branch").
- Branches can be searched by name and pull request title; their icon shows the latest run status.
- Branches of your own open `JetBrains/kotlin` pull requests and branches with unfinished runs are listed even when they
  do not exist locally, in gray and marked "(remote)".
- Branches that are checked out in another worktree are marked with the name of its folder.
- Local branches whose pull request is merged or closed can be removed together, after choosing them from a list.
- "Show in Git Log" in a branch's context menu filters the Git log by that branch.
- Running builds can be stopped; a new launch offers to stop unfinished runs on the same branch.

See [docs/remote-run.md](docs/remote-run.md) for details.

### Collapsing Test Data and Generated Tests in Changes Trees

The **Group By** menu (the eye icon in the toolbar of the Git log's changed files panel, the Commit tool window, etc.)
has two extra options that move files into a separate, collapsed node, so they don't clutter the list of changes:

- **Test Data**: files from `testData` directories and from the test data paths configured in the plugin settings
- **Generated Tests**: files from `tests-gen` directories

<!-- Plugin description end -->

## Build plugin from sources

The following command will build the plugin distribution to a file like `./build/distributions/kotlin-compiler-devkit-1.0.999-SNAPSHOT.zip`:

```shell
./gradlew buildPlugin
```
