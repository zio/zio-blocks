import { existsSync } from 'node:fs';
import { copyFile, mkdir, readFile, writeFile } from 'node:fs/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { join } from 'node:path';
import { collapseSameArtifact } from './lib/collapse.mjs';
import { overridePrincipleText } from './lib/override.mjs';
import { parseIndex } from './lib/parse-index.mjs';
import { referenceGroups } from './lib/reference.mjs';
import { renameCategories } from './lib/rename.mjs';
import { splitCategories } from './lib/split.mjs';
import { resolveVersion } from './lib/version.mjs';

const REPO_ROOT = fileURLToPath(new URL('../../', import.meta.url));
const LANDING_ROOT = fileURLToPath(new URL('../', import.meta.url));

/**
 * Categories shown as two on the page: the blocks matching `where` move to a new category after the original. Empty:
 * the `###` headings of docs/index.md are the categories zio.dev/ecosystem shares with this site, and the landing page
 * shows them as they are.
 */
export const CATEGORY_SPLITS = [];

/**
 * Rows of docs/index.md that the /reference/ directory shows as links under another block instead of as rows of their
 * own (they have their own artifacts, so same-artifact folding alone would keep them): the blocks of the category
 * holding `into` that satisfy `where` fold into it.
 */
export const REFERENCE_FOLDS = [
  { into: 'Schema', where: (block) => / Codec$/.test(block.name) },
  { into: 'Configuration', where: (block) => /^Config (YAML|JSON|HOCON)$/.test(block.name) },
  { into: 'HTTP Model', where: (block) => block.name === 'HTTP Model Schema' },
  { into: 'Telemetry', where: (block) => block.name === 'OTLP Export' },
];

/** Principle texts shown instead of the (first sentence of the) text in docs/index.md. */
export const PRINCIPLE_TEXT = {
  'Cross-Platform': 'Most blocks build for JVM and Scala.js on Scala 3.9 and 3.10. The five foundation modules also build for Scala 2.13, on the JVM only.',
};

/** Category headings shown under a different name than the `###` heading in docs/index.md. Empty, as for splits. */
export const CATEGORY_RENAMES = {};

/** Brand files the site references, copied from assets/logo at build time (never committed twice). */
export const BRAND_ASSETS = [
  'zio-blocks-logo-on-dark.svg',
  'zio-blocks-logo-mono-white.svg',
  'zio-blocks-mark-favicon.svg',
  'zio-blocks-social-og.png',
];

/**
 * The landing page's text: the hero, the principles, the four "Four Blocks, in Code" walkthroughs and the compatibility
 * table. They live in docs/dev/landing.md, not in docs/index.md, so the Overview page (/overview) shows only the catalog,
 * the install line and the guides. docs/dev/ is never published (docusaurus.config.js `exclude`), and mdoc still
 * compiles the walkthrough code there.
 */
export const LANDING_SOURCE = 'docs/dev/landing.md';

/**
 * docs/index.md (the tagline and catalog) followed by the landing source, parsed as one document. The landing source
 * links to pages with `../guides/...` (it sits in docs/dev/, so its links are relative to that folder, which the fresh
 * website check needs); they are read here as the `./guides/...` links of docs/, which parseIndex expects.
 */
export async function readLandingDocument(repoRoot = REPO_ROOT) {
  const index = await readFile(join(repoRoot, 'docs/index.md'), 'utf8');
  const landing = await readFile(join(repoRoot, LANDING_SOURCE), 'utf8');
  return `${index}\n${landing.replaceAll('](../', '](./')}`;
}

export async function build({ repoRoot = REPO_ROOT, outDir = LANDING_ROOT, version } = {}) {
  const parsed = parseIndex(await readLandingDocument(repoRoot), {
    exists: (rel) => existsSync(join(repoRoot, 'docs', rel)),
  });
  const resolved = version ?? (await resolveVersion());

  const categories = renameCategories(
    splitCategories(collapseSameArtifact(parsed.categories), CATEGORY_SPLITS),
    CATEGORY_RENAMES,
  );
  const site = {
    version: resolved,
    ...parsed,
    principles: overridePrincipleText(parsed.principles, PRINCIPLE_TEXT),
    categories,
    reference: referenceGroups(parsed.categories, REFERENCE_FOLDS),
    deepDives: parsed.deepDives.map((d) => ({ ...d, install: d.install.replaceAll('@VERSION@', resolved) })),
    blockCount: categories.reduce((n, c) => n + c.blocks.length, 0),
  };

  await mkdir(join(outDir, 'src/data'), { recursive: true });
  await writeFile(join(outDir, 'src/data/site.json'), JSON.stringify(site, null, 2) + '\n');

  await mkdir(join(outDir, 'static/brand'), { recursive: true });
  for (const file of BRAND_ASSETS) {
    await copyFile(join(repoRoot, 'assets/logo', file), join(outDir, 'static/brand', file));
  }
  return site;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const site = await build();
    console.log(`landing: ${site.blockCount} blocks in ${site.categories.length} categories, version ${site.version}`);
  } catch (e) {
    console.error(`landing: ${e.message}`);
    process.exit(1);
  }
}
