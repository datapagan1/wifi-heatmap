# Documentation portal (preview only)

Astro Starlight builds the canonical Markdown in `docs/` with a site-only landing page, navigation, light/dark theme, and local Pagefind search. No site framework is needed to build or test the Android app. The frontmatter and internal links are generated in ignored directories during a build: edit the canonical Markdown, not generated pages. Website assets and styles live here. The favicon and header mark are generated from the owner-approved Android adaptive-icon vectors; edit the Android source artwork, not the generated SVG.

## Local preview

Use Node.js 24.24.0, npm and Python 3. From the repository root:

```sh
./gradlew :app:dokkaGeneratePublicationHtml "-PdocsRevision=$(git rev-parse HEAD)"
cd portal
npm ci --ignore-scripts --no-audit --fund=false
npm run build
cp -a ../build/docs/kotlin-reference dist/reference
npm run check
python3 -m http.server 8000 --directory dist
```

Open localhost:8000. CI uses the same source commit for the handbook and Dokka reference. Dokka is copied after the Starlight build so its own search remains separate from Pagefind's. The workflow uploads `documentation-preview` and `kotlin-reference` artifacts; unzip the former and serve its contents over HTTP, not as file:// URLs. The build does not publish or change GitHub Pages settings.

Run a handbook-only local preview without Gradle if needed: `npm run build`, then `python3 scripts/check-links.py dist --allow-missing-reference`. The reference link will intentionally not work until the real generated reference is copied. CI never uses this exception.

## Future releases

The initial portal describes unreleased main. At first release, build the released tag at the site root and main separately at `/next/`; each build has its own search index and exact source revision. To rehearse project-site routing, set `DOCS_BASE=/wifi-heatmap/next` during the build and pass the same base to the link checker. Do not copy one build into another version's search index or add a versioning plugin until it is needed. Deployment/visibility requires owner approval.

## Dependency maintenance

The lockfile is reviewed with dependency verification; install with `npm ci`. The Security workflow scans it directly with the pinned OSV scanner, separately from the Android runtime inventory. The current SVGO dependency tree requires selector/parser overrides: css-select 7.0.0, css-what 8.1.0, and domutils 4.1.2 resolve the CSS parser and deeply nested document advisories (GHSA-4x64-245j-54h4, GHSA-42h4-gpjh-8xhf and related advisories). These are build-time dependencies, not runtime network services. Remove the scoped overrides when SVGO updates its own dependency ranges, and rerun `npm audit --omit=dev`, both portal builds, local search and diagram/logo checks before updating.
