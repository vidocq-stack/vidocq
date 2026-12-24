---
name: Robustness finding
about: A defect found by a fuzz target, a chaos test or a soak run that a client cannot trigger. Never a vulnerability.
title: ""
labels:
  - bug
---

<!--
Before you open this issue:
- If a client could trigger the defect over the network (crash, hang, memory or thread exhaustion, leak), it is a
  vulnerability: report it in private, see https://codefloe.com/Vidocq/governance/src/branch/main/SECURITY.md
- Never paste the crashing input, the corpus or the stack trace of an unfixed crash here: they go in the pull
  request that fixes the defect, as a seed and a test.
Guide: https://codefloe.com/Vidocq/governance/src/branch/main/TESTING-AND-REPORTING.md
Add the label of the component when it has one.
-->

## Found by

- Kind: <!-- fuzz target / chaos test / soak run -->
- Target or test: <!-- e.g. chappe-fuzz HttpRequestParserFuzzTest#parseHeads -->
- Commit of `main`, and date:

## Behaviour

What went wrong, in words: the exception type, the bound that was crossed, the trend of the soak sampler. Not the
input.

## Expected

The documented refusal of the parser, or the bound the test states.

## `BUG.md`

<!-- The id of the BUG.md entry (BUG-<yyyymmdd>-<nn>) and its component. -->

## Umbrella

Part of #279 (robustness for 1.0.0).
