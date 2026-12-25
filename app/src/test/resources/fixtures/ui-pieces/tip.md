Tip is $12.96–$17.28 depending on the rate, so each person pays roughly $33–$34.56. Pick a rate below and the numbers update.

```ui
{"type":"stack","children":[{"type":"pick","name":"rate","label":"Tip","options":[15,18,20],"value":18},{"type":"stack","row":true,"children":[{"type":"stat","label":"Tip","value":"{round(86.40 * rate / 100, 2)}","unit":"$"},{"type":"stat","label":"Total","value":"{round(86.40 * (1 + rate / 100), 2)}","unit":"$"},{"type":"stat","label":"Each (÷3)","big":true,"value":"{round(86.40 * (1 + rate / 100) / 3, 2)}","unit":"$"}]}]}
```
