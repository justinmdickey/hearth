Set your run, and I will write the plan.

```ui
{"type": "card", "title": "Next run", "children": [{"type": "slider", "name": "km", "label": "Distance", "min": 2, "max": 20, "value": 8, "step": 1, "unit": "km"}, {"type": "pick", "name": "pace", "label": "Pace", "options": ["Easy", "Steady", "Fast"], "value": "Easy"}, {"type": "toggle", "name": "hills", "label": "Hills", "value": false}, {"type": "button", "label": "Plan {km} km", "send": "Plan a run of {km} km at a pace that is {pace}, hills: {hills}"}]}
```
