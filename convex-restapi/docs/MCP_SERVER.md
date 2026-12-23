# Embedding the MCP server

`McpServer` serves the Model Context Protocol at one address on a Javalin server. A module
or application registers its tools, prompts, resources and skills, or subclasses `McpServer`
to supply them for each request. [CAD041](https://docs.convex.world/docs/cad/mcp) describes
the endpoint that Convex peers offer with it.

```java
McpServer mcp = new McpServer(Maps.of("name", "acme", "title", "Acme", "version", "1.0"));
mcp.registerTool(new MyTool());
mcp.setStatelessEnabled(true); // also serve MCP 2026-07-28
Javalin.create(config -> mcp.addRoutes(config.routes)).start(8080);
```

## Protocol revisions

| Revisions | A client opens with | Served |
|-----------|---------------------|--------|
| 2025-03-26, 2025-06-18, 2025-11-25 | `initialize` | Always |
| [2026-07-28](https://modelcontextprotocol.io/specification/2026-07-28) | Any request, which names its version in `_meta` | After `setStatelessEnabled(true)` |

Both kinds of client use the same address, and enabling 2026-07-28 does not change what an
older client receives. It is off by default because a client that supports both moves to
2026-07-28, which has no sessions and no GET stream. Convex peers leave it off: their
`watchState` tool reports changes on the GET stream.

Inside a hook, `McpServer.getCurrentProtocolVersion()` is `"2026-07-28"`, or null for an
older client.

## Hooks

Registries suit a fixed set. Override a hook to answer for the current caller, whose request
is `McpServer.getCurrentContext()`.

| Supplies | Register | Override |
|----------|----------|----------|
| Tools | `registerTool` | `listTools`, `toolCall`; `toolInputSchema` if those tools use `x-mcp-header` |
| Prompts | `registerPrompt` | `listPrompts`, `promptGet`, and `buildCapabilities` to declare them |
| Resources | `registerResource` | `resources`, `findResource`, `resourceTemplates`, with `setResourcesEnabled(true)` |
| Skills | `registerSkill` | `skills`, `findSkill`, with `setSkillsEnabled(true)` |
| Other methods | | `handleMethod` |
| Extensions | `registerExtension` | `buildCapabilities` |

A feature that `buildCapabilities` does not declare is not served to a 2026-07-28 client.

### Answering a request yourself

Override `handleRequest(ctx, request)` to stream an answer. For 2026-07-28, the headers and
metadata have already been checked. Pass the final response through
`completeResponse(request, response)`, which adds the fields the client's revision needs and
leaves an older client's response alone. It may be called on any thread.

An override of `handlePost` that answers requests itself must call `checkRequest(ctx, request)`
first, and send any error it returns with `sendError(ctx, error)`.

### Caching

Results tell a 2026-07-28 client whether it may reuse or share them. The default is
`ttlMs` 0 and `cacheScope` `private`. Override `cacheHints(method)` to allow more, or put the
fields in a result. Use `public` only for a result that is the same for every caller.

## Resources and skills

`McpResource.create(uri, name, mimeType, content)` makes a resource from text or bytes.

`McpSkill` makes an [Agent Skill](https://agentskills.io/specification) for the
[MCP Skills extension](https://modelcontextprotocol.io/extensions/skills):

```java
McpSkill skill = McpSkill
    .create("skill://acme/refunds/SKILL.md",
        Maps.of("name", "refunds", "description", "Refund an order"),
        "# Refunds\n\nFollow `references/policy.md`.\n")
    .withFile("references/policy.md", "text/markdown", policy);
```

It writes `SKILL.md`, and gives the digest and size of the same bytes. It throws
`IllegalArgumentException` for a skill that breaks the specification's rules, since a client
may refuse the whole list for one of them. An application that builds skills from user data
should leave out a skill that fails.

`findSkill` may return a skill that `skills` leaves out, and its files are then readable too.
Both must check that the caller may use the skill. Older clients cannot list skills, but see
each listed `SKILL.md` as an ordinary resource. `resources/directory/read` is not offered.

## Subscriptions

`subscriptions/listen` streams stay open, and report no changes, since the server declares no
change notifications. `setMaxSubscriptions` limits how many may be open; 0 turns the method
off. Call `closeSubscriptions()` before stopping the HTTP server, which otherwise waits for them.
