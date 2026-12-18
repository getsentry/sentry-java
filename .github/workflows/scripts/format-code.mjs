// @ts-check
/**
 * Helpers for `.github/workflows/format-code.yml`, run by actions/github-script.
 *
 * The format job runs PR code without secrets and hands the formatted files over as an artifact.
 * The push job commits them with a GitHub App token through the Git Data API, because pushes made
 * with GITHUB_TOKEN don't start workflow runs, so the formatting commit would get no CI.
 */
import {copyFileSync, mkdirSync, readFileSync, statSync, writeFileSync} from 'node:fs';
import {dirname, isAbsolute, join, normalize} from 'node:path';

export const COMMIT_MESSAGE = 'Format code';
export const MANIFEST = 'manifest.json';
export const FILES_DIR = 'files';

const MODES = new Set(['100644', '100755']);

/**
 * @typedef {{path: string, mode: '100644' | '100755'}} FormattedFile
 * @typedef {{owner: string, repo: string}} Repo
 */

/**
 * Copies every file `make format` changed into `outputDir`, with a manifest of paths and modes,
 * and sets the `changed` output.
 *
 * @param {{
 *   core: {setOutput: (name: string, value: string) => void, info: (m: string) => void, error: (m: string) => void},
 *   exec: {getExecOutput: (cmd: string, args: string[], opts: {cwd: string, silent: boolean}) => Promise<{stdout: string}>},
 *   outputDir: string,
 *   workspace: string,
 * }} args
 */
export async function collectFormattedFiles({core, exec, outputDir, workspace}) {
  const {stdout} = await exec.getExecOutput('git', ['diff', '--name-only', '-z'], {
    cwd: workspace,
    silent: true,
  });
  const paths = stdout.split('\0').filter(Boolean);
  core.setOutput('changed', String(paths.length > 0));
  if (paths.length === 0) {
    core.info('All code formatted correctly.');
    return;
  }

  /** @type {FormattedFile[]} */
  const files = paths.map((path) => {
    const source = join(workspace, path);
    const target = join(outputDir, FILES_DIR, path);
    mkdirSync(dirname(target), {recursive: true});
    copyFileSync(source, target);
    // Artifacts drop file modes, so record the exec bit for the commit.
    return {path, mode: statSync(source).mode & 0o111 ? '100755' : '100644'};
  });
  writeFileSync(join(outputDir, MANIFEST), JSON.stringify(files));
  core.error(
    `Unformatted code in ${files.length} file(s). Run \`make format\` and push. ` +
      'On PRs from a branch in this repository, the Push Formatted Code job pushes the fix and CI reruns on it.'
  );
}

/**
 * @param {string} text
 * @returns {FormattedFile[]}
 */
export function parseManifest(text) {
  const data = JSON.parse(text);
  if (!Array.isArray(data) || data.length === 0) {
    throw new Error(`${MANIFEST} must be a non-empty array`);
  }
  for (const entry of data) {
    const path = entry?.path;
    if (
      typeof path !== 'string' ||
      isAbsolute(path) ||
      normalize(path) !== path ||
      path.split('/').includes('..') ||
      path === '.git' ||
      path.startsWith('.git/')
    ) {
      throw new Error(`${MANIFEST} has an invalid path: ${JSON.stringify(path)}`);
    }
    if (!MODES.has(entry.mode)) {
      throw new Error(`${MANIFEST} has an invalid mode for ${path}: ${JSON.stringify(entry.mode)}`);
    }
  }
  return data;
}

/**
 * Commits the collected files on top of the PR head and fast-forwards the PR branch to it.
 * Fails instead of overwriting if the branch moved since the format job ran.
 *
 * @param {{
 *   github: {rest: {git: {
 *     getCommit: (p: Repo & {commit_sha: string}) => Promise<{data: {tree: {sha: string}}}>,
 *     createBlob: (p: Repo & {content: string, encoding: 'base64'}) => Promise<{data: {sha: string}}>,
 *     createTree: (p: Repo & {base_tree: string, tree: Array<{path: string, mode: string, type: 'blob', sha: string}>}) => Promise<{data: {sha: string}}>,
 *     createCommit: (p: Repo & {message: string, tree: string, parents: string[]}) => Promise<{data: {sha: string}}>,
 *     updateRef: (p: Repo & {ref: string, sha: string, force: boolean}) => Promise<unknown>,
 *   }}},
 *   context: {repo: Repo},
 *   core: {info: (m: string) => void},
 *   inputDir: string,
 *   headRef: string,
 *   headSha: string,
 * }} args
 */
export async function pushFormattedFiles({github, context, core, inputDir, headRef, headSha}) {
  const files = parseManifest(readFileSync(join(inputDir, MANIFEST), 'utf8'));
  const {owner, repo} = context.repo;

  const {data: head} = await github.rest.git.getCommit({owner, repo, commit_sha: headSha});
  const entries = [];
  for (const {path, mode} of files) {
    const content = readFileSync(join(inputDir, FILES_DIR, path)).toString('base64');
    const {data: blob} = await github.rest.git.createBlob({owner, repo, content, encoding: 'base64'});
    entries.push({path, mode, type: /** @type {const} */ ('blob'), sha: blob.sha});
  }
  const {data: tree} = await github.rest.git.createTree({
    owner,
    repo,
    base_tree: head.tree.sha,
    tree: entries,
  });
  const {data: commit} = await github.rest.git.createCommit({
    owner,
    repo,
    message: COMMIT_MESSAGE,
    tree: tree.sha,
    parents: [headSha],
  });
  await github.rest.git.updateRef({owner, repo, ref: `heads/${headRef}`, sha: commit.sha, force: false});
  core.info(`Pushed ${commit.sha} to ${headRef}.`);
}
