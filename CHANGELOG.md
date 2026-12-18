<!-- Keep a Changelog guide -> https://keepachangelog.com -->
<!-- Entries are grouped by date, as the version is only generated when GitHub Actions publishes the plugin. -->

# Changelog

## 2026-12-18
- Support local branches whose upstream has another name in the "Kotlin PRs & Builds" tool window. They show the pull
  request and the builds of their upstream, whose name follows their own, instead of listing it as a separate "(remote)"
  branch. Launching a test run, creating a pull request and removing the branches of finished pull requests use the
  upstream, too.

## 2026-12-17
- Mark branches that are checked out in another worktree with the name of its folder in the "Kotlin PRs & Builds" tool
  window. The tooltip shows the full path.
- Don't treat the `GENERATED_FIR_TAGS` comment at the end of a test data file as a part of its last `// FILE:`. It is now
  highlighted as a comment whatever the language of that file is.
- Show the code owner of the opened file in the status bar, as defined in `.space/CODEOWNERS`. Click it to open the pages
  of the owners on GitHub or the rule that applies to the file.
- Add "Manage Test Data" to the context menu of builds, failed test classes and failed tests in the "Kotlin PRs & Builds"
  tool window. It checks or updates the test data files of the selected failed tests.
- Sort the failed test classes and the tests in them alphabetically in the "Kotlin PRs & Builds" tool window. Muted tests
  are still listed last in their class.
- Add the MCP tool `get_kotlin_test_command` for AI agents. It returns the Gradle arguments that run the tests for the
  given test data files or directories.
- Shorten the result of `get_kotlin_test_command`: the other runners are counted by module, and only named with
  `listRunners`. An empty list of paths is now an error instead of an empty result.

## 2026-12-16
- Rework the split of the test data editor: each side has a header with the suffix of its file, and the controls of the
  related file (choose, diff, orientation, close) are right above it. While the split is closed, related files can be
  opened with "Related Files" next to the test controls.
- Keep the last used kind of related file when opening a test that doesn't have one, and close the split instead of
  showing another file when the related file is deleted.
- Show branches that do not exist locally in gray in the "Kotlin PRs & Builds" tool window, and no longer list deleted
  branches just for their finished TeamCity runs.
- Mark branches with a pull request with just the pull request icon in the "Kotlin PRs & Builds" tool window, without the
  GitHub logo.
- Show the number of unresolved review threads of a branch's open pull request in the "Kotlin PRs & Builds" tool window.
- Add "Open Pull Request Timeline in IDE" to the context menu of the branches in the "Kotlin PRs & Builds" tool window.
- Show the kind of the run in progress on the loading spinner of a branch in the "Kotlin PRs & Builds" tool window: "RR"
  for a remote run, "DR" for a dry run and "SM" for a safe merge.
- Mark the actions that open a pull request in the browser, on GitHub or in Delta, with a small arrow in the "Kotlin PRs
  & Builds" tool window.
- Group the branches in the "Kotlin PRs & Builds" tool window by the status of their pull request, the ones you can act
  on first: ready to merge, changes requested, missing reviewers, waiting for review, merged, and branches without a
  pull request last. The checked out branch is the first one in its group.
- Mark builds that were loaded with "Refresh TeamCity Builds", and their branches, with a pin icon in the "Kotlin PRs &
  Builds" tool window.

## 2026-12-15
- Rename the "Remote Run" tool window to "Kotlin PRs & Builds".
- List the branches of your own open `JetBrains/kotlin` pull requests in the "Kotlin PRs & Builds" tool window even when
  they do not exist locally, marked "(remote)". "Checkout Branch" and the launch actions fetch such a branch first.
- Resolve the pull requests in the "Kotlin PRs & Builds" tool window in parallel and show each one as soon as it is
  known.
- Show the title of a branch's open or merged pull request in the "Kotlin PRs & Builds" tool window.
- Order the branches in the "Kotlin PRs & Builds" tool window by the status of their pull request, the ones you can act
  on first: approved, changes requested, missing reviewers, waiting for review, merged, and branches without a pull
  request last.
- Match pull request titles, too, in the search field of the "Kotlin PRs & Builds" tool window.
- Add "Remove Branches of Merged or Closed Pull Requests" to the toolbar of the "Kotlin PRs & Builds" tool window. It
  lists the local branches whose pull request is merged or closed and removes the selected ones. Worktrees that have a
  selected branch checked out are switched to a detached HEAD after a warning.
- Add "Show in Git Log" to the context menu of a branch in the "Kotlin PRs & Builds" tool window.
- Fetch the TeamCity builds of the checked out branch and of every branch with an open or merged pull request in the
  "Kotlin PRs & Builds" tool window instead of the 10 most recently checked out branches. Use "Refresh Branch" for other
  branches.

## 1.0.156
- Add an experimental option to nest the variants of a test data file under its main file in the Project View: `foo.txt`,
  `foo.fir.txt` and `foo.ll.kt` show up as children of `foo.kt`. It is off by default; turn it on with the
  `kotlin.compiler.devkit.project.view.nest.test.data.variants` registry key. It applies to the directories under the
  configured test data files and follows the "File Nesting" option of the Project View.
  "Select in Project View" and autoscroll from source select the main file for a variant nested under a Kotlin file.

## 1.0.155
- Add the "Remote Run" tool window: launch, follow and stop aggregate TeamCity test runs for local branches, with test
  counts and navigation to failed tests. The runs of the recently checked out branches are fetched automatically —
  including safe merges, which are marked by dedicated safe-merge icons and follow the aggregate gate the
  Safe-Merge Coordinator launched. See [docs/remote-run.md](docs/remote-run.md).
- Add "Launch: Safe Merge Dry Run (Rebase)" to the branch context menu of the "Remote Run" tool window: it resolves the
  branch's open `JetBrains/kotlin` pull request and starts the Safe-Merge Coordinator in dry-run mode, following
  the aggregate gate it launches.
- Mark branches with an open `JetBrains/kotlin` pull request with a GitHub logo in the "Remote Run" tool window and
  add "Open Pull Request" to their context menu; the open pull request of every listed branch is resolved through the
  GitHub plugin, at most once a minute. The GitHub requests — also of the safe-merge pull-request resolution —
  authenticate with the GitHub account configured in the IDE, which GitHub's GraphQL API effectively requires. See
  [docs/remote-run.md](docs/remote-run.md).
- Add "Open Pull Request in IDE" next to "Open Pull Request" in the branch context menu of the "Remote Run" tool
  window: it opens the branch's open or merged pull request in the GitHub integration's "Pull requests" tool window,
  and is hidden when the GitHub integration is not installed or not configured.
- Add "Create Pull Request" to the branch context menu of the "Remote Run" tool window for branches the GitHub
  integration resolved without an open or merged `JetBrains/kotlin` pull request: it opens the GitHub compare page
  that creates the pull request for the branch.
- Show the code owners review of a branch's open `JetBrains/kotlin` pull request next to its GitHub logo in the
  "Remote Run" tool window, as the `kotlin-safemerge` bot reports it in its "Code Owners" comment: changes requested,
  awaiting review, missing reviewer, approved, or a red cross when the comment is missing. Hovering the icon lists who
  requested changes, whose review is pending and which subsystems have no reviewer. A branch whose latest pull request
  is merged shows a purple circle instead. See [docs/remote-run.md](docs/remote-run.md).
- Add "Dry Run" and "Safe Merge" to the context menu of branches with an open `JetBrains/kotlin` pull request in the
  "Remote Run" tool window: they comment `/dry-run` or `/safe-merge` on the pull request for the `kotlin-safemerge`
  bot through the GitHub CLI (`gh`). "Safe Merge" is offered only once every code owners rule is approved.
- Add "Run Tests Locally" actions to the "Remote Run" tool window.
- Show the severity of diagnostics declared in a `KtDiagnosticsContainer` as a colored badge in Quick Documentation,
  together with its KDoc, the language feature of deprecation diagnostics, the positioning strategy, the PSI type and
  the containing container.

## 1.0.113
- Migrate test data manager actions to the `checkTestData` / `updateTestData` Gradle tasks (options passed as `-P` properties). The removed `manageTestDataGlobally` task is no longer used.

## 1.0.68
- Support folding of `// EXPECTATIONS` groups in stepping tests

## 1.0.67
- Support `--incremental` flag in `manageTestDataGlobally` command via new `Update Test Data (Incremental)` action.

## 1.0.66
- Add actions to run `manageTestDataGlobally` for selected files.

## 0.0.19
- Fixed an issue when "Available files" combo box didn't update until the editor was closed and reopened again.

## 0.0.18
- Fix searching for additional related files when $TEST_DATA_FILE$ doesn't contain subdirectories.

## 0.0.17
- Fix an NPE that occured sometimes when searching for additional related files.

## 0.0.16
- Support specifying search paths for additional related files.

## 0.0.15
- Migrate plugin to 213 platform

## 0.0.14
- Fix `UninitializedPropertyAccessException` on 212 platform

## 0.0.13
- Limit max compatible version with 2021.2 

## 0.0.12
- Initial release of plugin
