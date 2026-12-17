/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.attache.chat

/** Claude Code's live status line, `✻ Jitterbugging… (13s · ↓ 649 tokens)`,
 * as attache-host reads it (`screen`). */
data class AgentActivity(
    /** The word with its ellipsis, `Jitterbugging…`. */
    val verb: String,
    /** What is in the brackets, minus the key hint; null when there is none. */
    val detail: String?,
)

/** One step of the plan an agent keeps while a turn runs, as attache-host
 * sends it (`follow`'s `plan`, 0.3.26): agy's `update_steps`. agy draws
 * them under its spinner cut to the pane's width and to six rows; these
 * are whole. */
data class PlanStep(
    val title: String,
    /** The agent's own word: `pending`, `in_progress`, `done`, `skipped`,
     * `failed`. */
    val status: String,
)
