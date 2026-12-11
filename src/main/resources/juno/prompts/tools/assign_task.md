# assign_task

Juno only. Gives an agent a task. It goes into the agent's conversation at once (into its current turn if it is
working). When the agent finishes, its report comes back to you.

## Parameters
- `to`: the agent's name.
- `task`: the task, self-contained: goal, facts, what done looks like.
