<img src="assets/icon.svg" width="64" height="64" alt="">

# FileXplorer

A technical Android file explorer intended to work on GrapheneOS.

Every open directory must expose its full, exact path. Directory contents use a detailed list with the information expected from `ls -al`.

## Project status

Functionality and UI decisions are agreed: dense B Wrap with a genuine live terminal, Termux-style extra keys, and disabled terminals for locations without shell access. The final specification is published. The native app now composes local/SAF browsing, durable jobs, the approved workspace UI, a retained code editor/viewer and the source-built local zsh terminal with its exact extra-key strip. Protocol, search, archive and credential services also exist, but several user flows, weaker-backend operations, SSH synchronization and recovery features remain unfinished. Host/build checks pass at recorded milestones; no Android runtime acceptance or private release is claimed. HTML previews remain simulations.

- [Design interview and requirements](docs/design.md)
- [Agreed functionality](docs/functionality.md)
- [V1 specification](docs/specifications/filexplorer-v1.md) — implementation issue #1
- [Domain glossary](GLOSSARY.md)
- [Foundation build and integration notes](docs/development.md)
- [Current integration and remaining v1 work](docs/research/application-integration.md)
- [Implementation progress and milestone history](docs/implementation.md)
- [Interactive UI examples](docs/ui-examples/index.html) and [design rationale](docs/ui-examples/README.md)
- UI review
- [Dense Atlas iterations](docs/ui-examples/atlas-iterations/index.html)
- [Selected Wrap terminal preview](docs/ui-examples/wrap-terminal/index.html)

This repository is private under `muntedcrocodile`.
