import type { Rule } from "@sentry/decision-model-linter";

/**
 * A rule asked as a yes/no question. `yes` describes the problem, and a yes answer reports `report`.
 * Every rule starts at `warn`; a rule moves to `error` only once it has proven precise on real PRs.
 */
export function yesNo(
  prompt: string,
  yes: string,
  no: string,
  report: string,
  settings: Omit<Rule, "prompt" | "values"> = {},
): Rule {
  return {
    ...settings,
    prompt,
    values: [
      { value: "TRUE", description: yes, report, severity: "warn" },
      { value: "FALSE", description: no },
    ],
  };
}
