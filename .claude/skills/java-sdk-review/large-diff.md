# Large diff

Use this when the diff has more than 1,000 changed lines outside tests, generated files (`.api`),
and lockfiles. One pass over a diff of this size loses attention on the late files.

1. Split the changed files into at most 8 groups. Keep a source file and its tests in the same
   group. Keep the files of one module, or of sibling modules (`javax` and `jakarta` variants,
   versions of the same library), together.
2. Start one child agent for each group. Give it:
   - the PR number, the head commit, and the base commit,
   - its file list,
   - the paths of `SKILL.md`, `rules.md`, and the `.cursor/rules/` files for its area,
   - the task: do steps 2 and 3 of `SKILL.md` for these files, and return each candidate with its
     location, its one-line claim, its kind (bug, rule, test, or text), and the proof that it
     found. It does not write the review.
3. Do the cross-file checks yourself: the diff against the description and the linked issue, sibling
   paths across groups, threads and locks shared across groups, and changes to public API and
   `.api` files.
4. Do step 4 of `SKILL.md` (verify) on all candidates, also the ones from the child agents. A
   candidate from a child agent is a claim, not a finding.
5. If a group did not get a full check (a child agent failed or stopped early), name the files in
   the questions for the human reviewer.

Done when each group has returned or is named in the review body, and each candidate has passed or
failed the gate.
