# Skills extension

🎯 `tachyon-extensions-skills` serves Agent Skills over MCP ([SEP-2640](https://github.com/modelcontextprotocol/modelcontextprotocol/blob/main/docs/seps/2640-skills-extension.mdx)).

- **SKILL-01** MUST — Declare the Resources capability, even for an empty catalog.
  - Spec (SEP-2640, Capability Declaration): "A server declaring this extension MUST also declare the `resources` capability."
  - Tachyon decision: `build()` fails when resources are turned off.
