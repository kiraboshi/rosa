package com.mobiinfer.demo.agent

/**
 * A skill, as in Pi's `SKILL.md`: a name and a one-line description that the
 * agent sees in every prompt, and a body it reads with `load_skill` when the
 * description fits the task.
 */
data class Skill(val name: String, val description: String, val body: String)
