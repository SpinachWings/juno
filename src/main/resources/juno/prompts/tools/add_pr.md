# add_pr

Adds a pull request or merge request you opened to Juno's PRs tab, where the user keeps track of them. One opened with
the GitHub or GitLab MCP tools is added by itself; call this after opening one any other way (`gh`, `glab`, a push
that created it). Juno adds it only for a repository in your folders.

## Parameters
- `url`: the PR's or MR's web link.
- `title`: its title.
- `branch`: the branch it comes from.
