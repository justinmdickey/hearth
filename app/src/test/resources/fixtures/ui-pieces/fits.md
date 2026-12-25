The small one is enough for two people.

```ui
{"type":"stack","children":[
 {"type":"table","columns":["Tent","Price","Weight"],"rows":[["Fern 2","$180","1.9 kg","good"],["Moss 3","$240","2.6 kg","warn"],["Oak 4","$310","4.1 kg","bad"]]},
 {"type":"compare","columns":["Fern 2","Oak 4"],"rows":[{"label":"Sleeps","Fern 2":"2","Oak 4":"4"},{"label":"Pitch time","Fern 2":"6 min","Oak 4":"15 min"},{"label":"Price","Fern 2":"$180","Oak 4":"$310"}]},
 {"type":"chart","kind":"bar","stacked":true,"title":"Cost of three trips","unit":"$","labels":["Lake","Coast","Hills"],"series":[{"name":"Travel","values":[40,120,65]},{"name":"Pitch","values":[60,90,30]},{"name":"Food","values":[80,110,75]}]},
 {"type":"text","text":"The Fern 2 is also the lightest."}
]}
```
