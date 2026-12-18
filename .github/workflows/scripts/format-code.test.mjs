import assert from 'node:assert/strict';
import {chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';

import {
  COMMIT_MESSAGE,
  FILES_DIR,
  MANIFEST,
  collectFormattedFiles,
  parseManifest,
  pushFormattedFiles,
} from './format-code.mjs';

function fakeCore() {
  return {
    outputs: {},
    errors: [],
    setOutput(name, value) {
      this.outputs[name] = value;
    },
    info() {},
    error(message) {
      this.errors.push(message);
    },
  };
}

function fakeExec(stdout) {
  return {
    calls: [],
    async getExecOutput(cmd, args, opts) {
      this.calls.push({cmd, args, opts});
      return {stdout};
    },
  };
}

function fakeGithub() {
  const calls = [];
  const record = (name, data) => async (params) => {
    calls.push({name, params});
    return {data};
  };
  let blobs = 0;
  return {
    calls,
    rest: {
      git: {
        getCommit: record('getCommit', {tree: {sha: 'base-tree'}}),
        createBlob: async (params) => {
          calls.push({name: 'createBlob', params});
          blobs += 1;
          return {data: {sha: `blob-${blobs}`}};
        },
        createTree: record('createTree', {sha: 'new-tree'}),
        createCommit: record('createCommit', {sha: 'new-commit'}),
        updateRef: record('updateRef', {}),
      },
    },
  };
}

const context = {repo: {owner: 'getsentry', repo: 'sentry-java'}};

test('collect sets changed=false and writes nothing when the tree is clean', async () => {
  const workspace = mkdtempSync(join(tmpdir(), 'ws-'));
  const outputDir = join(mkdtempSync(join(tmpdir(), 'out-')), 'formatted');
  const core = fakeCore();
  const exec = fakeExec('');

  await collectFormattedFiles({core, exec, outputDir, workspace});

  assert.deepEqual(exec.calls, [
    {cmd: 'git', args: ['diff', '--name-only', '-z'], opts: {cwd: workspace, silent: true}},
  ]);
  assert.deepEqual(core.outputs, {changed: 'false'});
  assert.deepEqual(core.errors, []);
  assert.equal(existsSync(outputDir), false);
});

test('collect copies changed files and records their modes', async () => {
  const workspace = mkdtempSync(join(tmpdir(), 'ws-'));
  mkdirSync(join(workspace, 'sentry/src'), {recursive: true});
  writeFileSync(join(workspace, 'sentry/src/A.java'), 'class A {}\n');
  writeFileSync(join(workspace, 'gradlew'), '#!/bin/sh\n');
  chmodSync(join(workspace, 'gradlew'), 0o755);
  const outputDir = join(mkdtempSync(join(tmpdir(), 'out-')), 'formatted');
  const core = fakeCore();

  await collectFormattedFiles({
    core,
    exec: fakeExec('sentry/src/A.java\0gradlew\0'),
    outputDir,
    workspace,
  });

  assert.deepEqual(core.outputs, {changed: 'true'});
  assert.equal(core.errors.length, 1);
  assert.deepEqual(JSON.parse(readFileSync(join(outputDir, MANIFEST), 'utf8')), [
    {path: 'sentry/src/A.java', mode: '100644'},
    {path: 'gradlew', mode: '100755'},
  ]);
  assert.equal(readFileSync(join(outputDir, FILES_DIR, 'sentry/src/A.java'), 'utf8'), 'class A {}\n');
});

test('push commits the files on the PR head and fast-forwards the branch', async () => {
  const inputDir = mkdtempSync(join(tmpdir(), 'in-'));
  mkdirSync(join(inputDir, FILES_DIR, 'sentry/src'), {recursive: true});
  writeFileSync(join(inputDir, FILES_DIR, 'sentry/src/A.java'), 'class A {}\n');
  writeFileSync(join(inputDir, MANIFEST), JSON.stringify([{path: 'sentry/src/A.java', mode: '100644'}]));
  const github = fakeGithub();

  await pushFormattedFiles({
    github,
    context,
    core: fakeCore(),
    inputDir,
    headRef: 'feat/thing',
    headSha: 'head-sha',
  });

  const repo = context.repo;
  assert.deepEqual(github.calls, [
    {name: 'getCommit', params: {...repo, commit_sha: 'head-sha'}},
    {
      name: 'createBlob',
      params: {...repo, content: Buffer.from('class A {}\n').toString('base64'), encoding: 'base64'},
    },
    {
      name: 'createTree',
      params: {
        ...repo,
        base_tree: 'base-tree',
        tree: [{path: 'sentry/src/A.java', mode: '100644', type: 'blob', sha: 'blob-1'}],
      },
    },
    {
      name: 'createCommit',
      params: {...repo, message: COMMIT_MESSAGE, tree: 'new-tree', parents: ['head-sha']},
    },
    {
      name: 'updateRef',
      params: {...repo, ref: 'heads/feat/thing', sha: 'new-commit', force: false},
    },
  ]);
});

test('push makes no API calls for an invalid manifest', async () => {
  const inputDir = mkdtempSync(join(tmpdir(), 'in-'));
  writeFileSync(join(inputDir, MANIFEST), JSON.stringify([{path: '../escape', mode: '100644'}]));
  const github = fakeGithub();

  await assert.rejects(
    pushFormattedFiles({github, context, core: fakeCore(), inputDir, headRef: 'b', headSha: 's'}),
    /invalid path/
  );
  assert.deepEqual(github.calls, []);
});

test('parseManifest rejects unsafe paths, bad modes, and empty lists', () => {
  for (const path of ['/etc/passwd', 'a/../b', '../b', '.git/config', './a', 'a//b']) {
    assert.throws(() => parseManifest(JSON.stringify([{path, mode: '100644'}])), /invalid path/, path);
  }
  assert.throws(() => parseManifest(JSON.stringify([{path: 'a', mode: '120000'}])), /invalid mode/);
  assert.throws(() => parseManifest('[]'), /non-empty/);
  assert.deepEqual(parseManifest(JSON.stringify([{path: 'a/B.kt', mode: '100755'}])), [
    {path: 'a/B.kt', mode: '100755'},
  ]);
});
