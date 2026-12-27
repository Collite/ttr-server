# The Hartland sample as a commit with recipes

`RecipeLoader` reads it for the specs of what evaluates a recipe. The service itself passes these bundles over.

- `model/` and `automation/automation.ttrm` are texts of today's grammar.
- `automation/programs.json` holds the programs, and the world's grants and deployments of them. The grammar has no text
  for these any more, so `ProgramData` adds them to the loaded model.
- The four bundles are output of ttrp 0.22.3, manifest version 3. **They cannot be built again:** no later compiler reads
  their texts, which are in `Collite/ttr-core` at `grammar/v0.22.3`,
  `packages/kotlin/ttrp-frontend/src/test/resources/recipes/hartland-engine/`.

A world as it was before two cuts of the grammar, for the refusals, is in `../../pre-cut/world.ttrm`. What today's compiler
makes is in `../../compiled-bundles`.
