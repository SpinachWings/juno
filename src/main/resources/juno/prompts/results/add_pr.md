# Results: add_pr

## added
Added {{what}} to the PRs tab.

## already
{{what}} is already in the PRs tab.

## not-a-link
`{{url}}` isn't a pull request or merge request link. Give its web link (…/pull/12 or …/-/merge_requests/12).

## outside-folders
{{repo}} isn't one of your folders' repositories, so Juno didn't add it to the PRs tab. Tell the user: if they want
it listed there, they can add that project's folder to your folders (the ⋯ button at the top of your pane, then Add folder… under Folders, then Save) and tell
you; then call `add_pr` again with the same link.

## juno
`add_pr` is for agents working on code; Juno opens no PRs/MRs.
