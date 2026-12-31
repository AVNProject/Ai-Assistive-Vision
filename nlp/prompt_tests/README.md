# Prompt regression set (WS15-11)

`cases.json` holds 20 invented cases for `/describe`, `/ask` and `/screen/summarize`. `run_regression.py`
sends each one through the real contract model and prompt template, then scores the raw answer. **Run it
before every PR that changes a prompt.**

```sh
python nlp/prompt_tests/run_regression.py                              # golden answers, no network
python nlp/prompt_tests/run_regression.py --live --images <folder>     # real provider, costs money
```

| Check | Fails when |
| --- | --- |
| `length` | over the endpoint's word cap or contract length, or more than 2 sentences for `/describe` |
| `banned` | distance as a number, speed, an alert, medical advice, a safety claim, claiming an action, markdown, or the case's own `never` rules |
| `unsure` | the case is hard to see and the answer does not say so |
| `facts` | an expected fact is missing (each entry in `facts` lists accepted wordings) |

**What the default run proves:** the templates render and the golden answers follow the rules. It does not
judge a model. Only `--live` does that, and it needs the real adapters (WS15-07) and one picture per camera
case, named `<case id>.jpg`. Never use pictures of real people. `/describe` has no template yet (WS15-02), so
its live cases are skipped until its renderer is added to `RENDER`.

Reports go to `reports/` (not in Git). CI runs the default mode and the checks' own tests in
`backend/tests/test_prompt_regression.py`.
