# Results: request_permission (the message the agent gets)

## denied
The user denied this. Don't retry it; find another way or ask the user.

## cancelled
This request was cancelled ({{reason}}). Don't retry it; wait for the user.

## skipped
The user skipped this question without choosing. Don't ask it again right away: carry on with your best judgement and
say which choice you made, or ask in plain text and end your turn.

## replied
The user didn't pick from your choices; they replied in their own words instead (their answer to all of your
questions):

{{reply}}

## interjected
The user didn't answer this request; they wrote to you instead, so it wasn't run. Read what they said and go by it
(it may be to hold off, or to do it another way):

{{reply}}
