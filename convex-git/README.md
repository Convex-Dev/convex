# Convex Git

**Experimental in 0.8.21. Open only repositories whose Git metadata you trust.**
A `.git` file, linked worktree or alternate object store can direct access
outside the selected directory, including to another local repository.
Keep repository selection under host control. See the
[trust boundary and limits](docs/GIT.md#trust-boundary-and-limits) before
giving an agent access.

Use a local Git repository as a [DLFS](../convex-dlfs/docs/DLFS_DESIGN.md#custom-drives-and-java-nio)
drive. An agent can read a particular revision, experiment in a private working
copy and return a snapshot for review. The developer's checkout, index and branch
stay in place.

The optional, experimental Maven artifact is `world.convex:convex-git`. It depends on
`convex-core` and Eclipse JGit. Applications that only use DLFS need neither
this module nor JGit.

## A private working copy

```java
import convex.git.GitRepository;
import java.nio.file.Files;
import java.nio.file.Path;

try (var repo = GitRepository.open(Path.of("project"));
     var work = repo.workingCopy("HEAD")) {
    var fs = work.fileSystem();
    String readme = Files.readString(fs.getPath("/README.md"));
    Files.writeString(fs.getPath("/notes.md"), readme.lines().findFirst().orElse(""));

    var reviewed = work.snapshot();
    for (var change : reviewed.changes()) {
        System.out.println(change.status() + " " + change.path());
    }
}
```

No Git objects or refs are written by this example. The files come from the
selected commit, so unstaged files, staged changes and untracked host files
are absent. The working copy starts without a checkout or a complete tree walk.

## Host-controlled publication

Keep the `GitRepository` on the host. Give an agent the working filesystem or
a read-only snapshot as appropriate. A trusted host can create a new local
review branch from the exact snapshot it approved.

```java
var author = new org.eclipse.jgit.lib.PersonIdent("Dev Agent", "agent@example.org");
var commit = repo.createBranch("agent/readme", reviewed, author, "Draft notes");
```

Creating an existing branch fails. To continue editing, open a new working
copy from the returned commit ID. See [Git filesystem semantics](docs/GIT.md)
for revision selection, transactions, branch updates, storage and limitations.

Build from the repository root with `./mvnw -B test -pl convex-git -am`.
Native Git enables additional interoperability tests. The library itself
uses JGit and requires no Git executable.
