// The linter's globs have no brace expansion, so each extension is its own glob.
export const MAIN_JAVA = ["**/src/main/**/*.java"];
// sentry-compose is multiplatform and keeps its Android code in `androidMain`.
export const MAIN_KOTLIN = ["**/src/main/**/*.kt", "**/src/androidMain/**/*.kt"];
export const MAIN_SOURCES = [...MAIN_JAVA, ...MAIN_KOTLIN];
export const TEST_SOURCES = [
  "**/src/test/**/*.java",
  "**/src/test/**/*.kt",
  "**/src/androidUnitTest/**/*.kt",
  // Also matches flavor source sets such as `androidTestReplay`.
  "**/src/androidTest*/**/*.java",
  "**/src/androidTest*/**/*.kt",
  // Spring and servlet modules run tests against a real server in these source sets.
  "**/src/integrationTest*/**/*.java",
  "**/src/integrationTest*/**/*.kt",
];
