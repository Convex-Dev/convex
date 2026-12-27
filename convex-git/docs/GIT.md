# Git filesystem semantics

## Trust boundary and limits

`convex-git` is experimental in 0.8.21. **Open only repositories with
trusted local metadata.** Select the repository on the host. An agent
that can choose an arbitrary directory may gain access to another local
repository. A Git file may point elsewhere, linked worktrees share common
metadata, and alternate object stores may borrow objects from other paths.
These mechanisms apply even when the agent receives a read-only view.
See [Git repository layout](https://git-scm.com/docs/gitrepository-layout)
and [Git's security guidance](https://git-scm.com/docs/git#_security).

For third-party projects use a fresh clone created by the host in isolation.
Never open an uploaded `.git` directory directly. When processing untrusted
content, isolate the worker from unrelated repositories and credentials,
and enforce memory, CPU, time and disk quotas. JGit reads local configuration,
refs and packed objects below the adapter. The limits below cannot bound the
entire process or a caller's own recursive walk.

| Operation | Experimental limits |
| --- | --- |
| Select a revision | 16 annotated tags, 1 MiB per commit or tag |
| Browse refs | 8,192 local branches and tags combined, 64 MiB of revision data |
| Read a directory | 16,384 stored entries, 4 MiB of encoded Git tree data |
| Resolve or traverse paths | 128 levels |
| Read or install a blob | 64 MiB per file, including when using a persister |
| Review, export or publish | 65,536 entry visits and 64 MiB of content processed per operation |
| Review paths | 8,388,608 cumulative Java string length units |

Review charges each logical path, even when multiple names refer to one Git
object. It hashes changed content only when needed. Direct Git subtree exports
share a budget across descendants. On a limit error, treat the operation as
failed. No partial review should be used to approve publication. Apply a
separate input limit to uploads before buffering or streaming them to a writer.

## Choose a view

| API | What a reader sees |
| --- | --- |
| `repo.snapshot("HEAD")` | An immutable drive pinned at the resolved commit |
| `repo.workingCopy("refs/heads/main")` | An independent editable root based on that commit |
| `repo.entry("v1:src/Main.java")` | A single immutable entry |
| `repo.follow("feature/x")` | A read-only NIO mount resolving the local branch on each lookup |
| `repo.browse()` | A directory snapshot with `branches/` and `tags/` for comparing local refs |

Revision mounts have the selected tree at `/`, the same convention used by
[fsspec's Git filesystem](https://filesystem-spec.readthedocs.io/en/latest/_modules/fsspec/implementations/git.html).
Select `HEAD`, a named ref or a full commit or annotated tag object ID.
History expressions and abbreviated IDs are unsupported.
Use full ref names for disambiguation and full commit IDs for repeatable inputs.
The [revision and path](https://git-scm.com/docs/gitrevisions) form selects a
commit and a repository-relative path. Index stages, absolute paths and parent
traversal are outside this interface.

The separate browser takes inspiration from [JGitFS](https://github.com/centic9/JGitFS).
For example, `/branches/feature/x/README.md` denotes a file on branch
`feature/x`. Only tags that peel to commits appear. Ref enumeration need not
represent a single instant across branches. Each resulting tree is pinned.
Use a revision mount to address an arbitrary historical commit.

```java
var refs = repo.browse();
try (var fs = convex.lattice.fs.DLFS.mount(() -> refs)) {
    String old = Files.readString(fs.getPath("/tags/v1/README.md"));
    String current = Files.readString(fs.getPath("/branches/main/README.md"));
}
```

A channel opened on a following mount keeps the bytes it opened. For a
multi-file read that must agree, select one snapshot before reading the files.

## Git entries

The [Git data model](https://git-scm.com/docs/gitdatamodel) defines the tree
modes and object IDs. `GitEntry.metadata()` provides `:mode` as six octal digits,
`:type` as the Git object type and `:oid` as a hexadecimal string or nil for
pending content. `GitEntry.objectId()` and `mode()` return JGit types. Files with
identical blobs at distinct paths remain independent. Git does not store per-file
modification times, so this view reports the DLFS default of zero.

| Mode | Projection |
| --- | --- |
| `040000` | Directory with lazy child trees |
| `100644` | Regular file |
| `100755` | Executable file. Writing retains the bit. Use `work.setExecutable(path, flag)` to change it |
| `120000` | Read-only link target bytes. Links are never followed |
| `160000` | Read-only gitlink containing the referenced commit ID as hex. No submodule is fetched |

Link entries can be moved or deleted. Git paths must round-trip through UTF-8
and fit the DLFS component limit of 255 bytes. An unrepresentable directory
fails to load to avoid silently aliasing names or dropping siblings on write.
Blob data is raw, including Git LFS pointers and original line endings.
Checkout filters, ignore rules and worktree permissions do not apply.
Empty working directories can be used during editing. Newly empty directories
are omitted at publication, as in an ordinary Git working tree.

## Transactions and review

`GitDrive` is a [lattice component](../../convex-core/docs/LATTICE_APPLICATIONS.md)
with normal path operations and a Java NIO adapter. The component uses
[CAD 035 cursors](https://docs.convex.world/docs/cad/cursors) and the
[CAD 045 publication boundary](https://docs.convex.world/docs/cad/lattice_apps).
The projection can be exported as a [CAD 028 node](https://docs.convex.world/docs/cad/dlfs)
with `entry().toNode()`. Explicit export materialises the selected subtree.

```java
var draft = work.fork();
draft.execute(tx -> {
    tx.createDirectory("notes");
    tx.resolve("notes/task.md").setData(
        convex.core.data.Strings.create("Review requested").toBlob());
});
draft.sync();
var reviewed = work.snapshot();
```

A transaction installs its changes together into its own working copy.
Fork sync updates the parent cursor. Concurrent changes on both sides
conflict under the default component reconciliation policy. A fork of an
immutable snapshot is editable but cannot sync back to it. Keep external
effects out of retryable transactions.

Use `reviewed.changes()` for a file-level review against `baseCommit()`.
The result follows [Git name-status](https://git-scm.com/docs/git-diff)
with rename detection disabled. Each change contains a repository-relative
path, status (`A`, `D`, `M` or `T`) and nullable before and after entries.
Only the selected version is reviewed. Later edits remain separate.

## Publication and lifetime

The host explicitly chooses a local branch, identity, message and reviewed
snapshot. `createBranch` requires absence. `advanceBranch` requires a branch
whose tip still equals the base commit. Both take a short branch name and
create one unsigned commit with the base as its parent. The [expected-old-ID
check](https://git-scm.com/docs/git-update-ref) protects against concurrent
ref updates. A failed update can leave unreachable objects for Git to collect.
The drive stays on its original base. Reopen from the returned commit for
further edits. There is no automatic rebase, merge, push or checkout.

A branch checked out in the main or a linked worktree is refused. The
adapter uses Git's ref database to resolve the checkout. For
[reftable](https://git-scm.com/docs/reftable) repositories with linked
worktrees, both publication methods refuse all updates. Coordinate
checkout operations with publication since they do not share the ref update
lock. Prefer unique review branches. Host code should enforce repository,
path, branch and approval policy. A Java object passed to arbitrary in-process
code is not a sandbox. Keep the repository handle and the trusted working
state behind the host API.

Keep the repository and any backing store open while using derived views.
A saved cursor value depends on the source Git objects. Keep historical
commits reachable for as long as needed or export and persist a self-contained
DLFS snapshot before [Git garbage collection](https://git-scm.com/docs/git-gc).
This module targets local SHA-1 repositories supported by the bundled JGit.

Large blobs are loaded on demand. A channel still needs the file's logical
contents. Supply a caller-owned persister with `GitRepository.open(path, persister)`
for large files so completed blob branches can be saved incrementally and
released from working memory. Prefer `entry.write(stream)` or `newWriter`
with an explicit commit for whole-file replacement. Ordinary seekable writes
can expose intermediate chunks to readers of the same working copy.
