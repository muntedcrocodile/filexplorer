<img src="assets/icon.svg" width="64" height="64" alt="">

# FileXplorer

A technical Android file explorer intended to work on GrapheneOS.

Every open directory must expose its full, exact path. Directory contents use a detailed list with the information expected from `ls -al`.

## Project status

Functionality and UI decisions are agreed: dense B Wrap with a genuine live terminal, Termux-style extra keys, and disabled terminals for locations without shell access. The final specification is published. The first native slice builds an Android host and typed core contracts; backend IO, jobs, the real terminal, and the approved workspace UI remain to be integrated. HTML previews remain simulations.

- [Design interview and requirements](docs/design.md)
- [Agreed functionality](docs/functionality.md)
- [V1 specification](docs/specifications/filexplorer-v1.md) — implementation issue #1
- [Domain glossary](GLOSSARY.md)
- [Foundation build and integration notes](docs/development.md)
- [Implementation progress](docs/implementation.md)
- [Interactive UI examples](docs/ui-examples/index.html) and [design rationale](docs/ui-examples/README.md)
- UI review
- [Dense Atlas iterations](docs/ui-examples/atlas-iterations/index.html)
- [Selected Wrap terminal preview](docs/ui-examples/wrap-terminal/index.html)

This repository is private under `muntedcrocodile`.
