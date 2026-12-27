package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.Skill
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.ui.UiPanel
import com.mobiinfer.demo.agent.ui.UiPanelPolicy

/**
 * Skills that come with the app. They are listed and loaded like the agent's
 * own, and cannot be replaced by one of the same name.
 */
object BuiltinSkills {

    /** The whole plugin interface, in the form the model reads when it is about to write one. */
    val WRITING_PLUGINS = Skill(
        "writing-plugins",
        "How to write a plugin for this agent in JavaScript: registering a tool, results, errors, calling the phone's own tools, and calling a web service with a saved secret.",
        """
        # Writing a plugin

        A plugin is one JavaScript file. It runs once when it is loaded; it has no imports, no files and no network of its own. What it registers stays available as tools.

        ## A tool

        ```js
        mobi.registerTool({
          name: "word_count",                     // letters, digits, _ and -; unlike any other tool
          description: "Counts the words in a text.",
          parameters: {                           // JSON Schema for one object
            type: "object",
            properties: { text: { type: "string", description: "The text to count." } },
            required: ["text"],
            additionalProperties: false
          },
          execute: async (args) => {              // args is that object
            return String(args.text.trim().split(/\s+/).length);
          },
        });
        ```

        - Return a string for the model to read, at most about 2,000 characters. A number, object or array is turned into JSON text.
        - Fail with `throw new Error("what went wrong")`; the message comes back as the tool's error, so make it say what to change.
        - Keep state in the file's own variables if a tool needs to remember something between calls.
        - `console.log(text)` is for the app's log; the model does not see it.
        - A call may take up to ${PluginManager.TOOL_TIMEOUT_SECONDS} seconds and uses little memory: no long loops, no big data.

        ## The phone: `mobi.device`

        `await mobi.device.<module>.<method>({ ... })` runs one of the app's own tools with the arguments it takes, and returns what it said as a string. The plugin's `capabilities` must include the capability shown for the method, and the user is asked the first time just as for any tool.

        ${DeviceBridge.describeFor(Capability.entries.toSet()).replace("\n", "\n        ")}

        The arguments are the same ones the app's tool takes, as one object.

        ## Android's own classes: `mobi.android`

        Needs the capability `reflection`, and the user's permission. An object that is not plain data comes back as `{handle: n, class: "Name"}`; use `n` to call on it. Handle 0 is the app.

        ```js
        const b = await mobi.android.construct("java.lang.StringBuilder", ["Hello"]);
        await mobi.android.call(b.handle, "append", [" world"]);
        const text = await mobi.android.call(b.handle, "toString", []);
        await mobi.android.release(b.handle);
        const longer = await mobi.android.call("java.lang.Math", "max", [3, 7]); // a class name is a static call
        ```

        Some classes are kept out of reach, such as the app's own and Java's process and class-loading classes.

        Prefer `mobi.device` wherever a method there does the job.

        ## The internet: `mobi.http`

        Needs the capability `http`, and the user's permission the first time. `await mobi.http.request({ method, url, headers, body })` makes one request and answers `{ status, headers, body, truncated }`.

        - `url` is a full https address. The phone's own and private addresses are refused, and redirects are not followed: read `headers.location`.
        - `body` is text, or an object to send as JSON; the content type is then `application/json`, and `content_type` sets another. At most 512 KB of the answer is read, and `truncated` says it was cut.
        - Give the model only the part of `body` it needs.

        A key or token is never written into the file. Refer to a secret saved in the app's Settings as `${'$'}{secret:name}` in a header's value, in an ordinary string (not a template literal, which JavaScript would try to fill in itself), and name it in the plugin's `secrets` when you install it:

        ```js
        const reply = await mobi.http.request({
          method: "POST",
          url: "https://api.example.com/v1/ask",
          headers: { Authorization: "Bearer ${'$'}{secret:example}", "Content-Type": "application/json" },
          body: { question: args.question },
        });
        if (reply.status !== 200) throw new Error(`The service answered ${'$'}{reply.status}: ${'$'}{reply.body.slice(0, 200)}`);
        return JSON.parse(reply.body).answer;
        ```

        The app puts each value in as it makes the request: neither the plugin nor you ever see it. A request with a secret the plugin did not name, or that nobody has saved, fails and says which.

        ## Installing it

        These tools are not on offer until you call `load_tools` with `group` "plugins". Then call `create_plugin` with `name` (lower-case word), `description`, `capabilities` (a list, possibly empty), `secrets` (the names of the secrets it refers to, or left out) and `source` (the whole file). The user sees the code and the secrets and has to approve it. The tools are there from your next step; say in one line what each one is for. To change one later, use `update_plugin`.
        """
            .trimIndent(),
    )

    /** How to use render_ui: the page, and the little it can ask of the app. */
    val BUILDING_PANELS = Skill(
        "building-panels",
        "How to design a panel for render_ui: a page that fits a small card with no network, styled with the kit that comes with it, and the mobi bridge for sending a message, calling a tool and keeping state.",
        """
        # Designing a panel

        `render_ui` shows one page of HTML in the chat. Use it for what is clearer seen than read: a chart, a comparison table, a small form, a game.

        ## The page

        - One string of HTML with its CSS and JavaScript inline. Nothing loads from the network: no scripts, fonts, images or data. Draw with SVG or a `<canvas>`.
        - No `eval` or `new Function`: only code written in the page runs.
        - Dialogs do nothing in a panel: `alert`, `confirm` and `prompt` are ignored there. Show the result in the page instead.
        - It is a card about 320 dp tall and as wide as the chat, and it scrolls inside. Design for that: one idea, large type, little chrome.
        - Its theme follows the phone's: `@media (prefers-color-scheme: dark)` works. Set your own colours rather than relying on defaults.
        - A small style kit comes with every panel and follows that theme: the colours as CSS variables (`--bg`, `--fg`, `--muted`, `--line`, `--card`, `--accent`, `--good`, `--bad`) and the classes `card`, `row`, `col`, `grow`, `btn`, `btn primary`, `big`, `muted`, `good`, `bad`, `num`, `bar` and `grid`, with tables, inputs and selects styled plainly. Your own styles come after it and win. A page that wants none of it says so with `<meta name="mobi-kit" content="off">`.
        - At most ${UiPanel.MAX_HTML / 1024} KB in all.

        ## Talking to the agent: `mobi`

        The page has a small object, `mobi`, that speaks to the app:

        ```js
        await mobi.send("Show only the months over 20 °C");           // a follow-up message to the agent, as if the user typed it
        await mobi.callTool("calculator", { expression: "12*34" });   // one of: ${UiPanelPolicy.CALLABLE.sorted().joinToString(", ")}
        await mobi.getState();                                        // what the panel saved last time, or null
        await mobi.setState("mode=bar&month=6");                     // kept for this panel between shows
        await mobi.subscribe((feed) => draw(feed.engine, feed.running, feed.trace, feed.inspector.lifecycle, feed.inspector.timeline)); // what the engine is doing, pushed about every two seconds
        ```

        - `mobi.send` works only from a tap: call it in a click handler. From anywhere else it fails.
        - Each returns a promise, and a failure rejects with a message that says why.
        - `callTool` answers with what the tool keeps as data where it has any, and with its text otherwise: `model_status` gives an object of the engine's readings, `web_search` a list of results (`title`, `url`, `description`) and `recall` a list of memories (`id`, `text`); `get_device_info` gives lines, and `get_datetime` a whole line, such as
 `Local time: 2026-12-25 22:23:05, Friday Time zone: Australia/Sydney (UTC+11:00)`: take the part you need instead of showing all of it.
        - A message is at most ${UiPanelPolicy.MAX_TEXT} characters and the saved state ${UiPanelPolicy.MAX_STATE / 1024} KB.
        - Each call counts, up to ${UiPanelPolicy.MAX_CALLS} for one showing of the panel, and a web search is a real one on the user's key: read `model_status` when the panel is shown or on a tap, and leave a search to a tap.
        - `subscribe` calls its function about every two seconds while the panel is shown: `feed.engine` holds what `model_status` reads, as data, and `feed.running` whether the agent is working. No words of the chat are in it. It ends when the panel is let go of; `mobi.unsubscribe()` ends it sooner.
        - The panel is your own design: do not imitate a system dialog, and never ask for a password or a card number.

        ## After showing it

        The page loads in a moment. Check it before you describe it:

        - `panel_report` says whether the page is on screen, and gives its console, errors included, and what it asked of the app and what it got.
        - `panel_inspect` with `what` "tree" lists what it displays: the texts, buttons and fields, each with its position.
        - `panel_inspect` with `what` "eval" runs JavaScript in the page, such as `document.getElementById("clock").textContent`, and returns what it comes to. A promise is waited for, so `mobi.callTool("get_datetime", {})` shows what the page is given.
        - To try a button as a tap would: `document.getElementById("refresh").click(); await new Promise((done) => setTimeout(done, 300)); document.getElementById("clock").textContent`. That is not a tap for `mobi.send`, which only the user can set off.
        - Keep what it runs short. Code that never ends stops the page until the panel is shown again.

        A panel can be looked into only while its card is on screen. If something is wrong, show it again with `render_ui` and check once more. To change one that is shown already, call `render_ui` again with `replaces` set to the id it answered with (such as `call_abc`): the chat then keeps one panel there, the newest, and the old card shows none.

        Then say in a sentence what the panel shows and what its buttons do. The user may tap one, and its text arrives as their next message.
        """
            .trimIndent(),
    )

    val all: List<Skill> = listOf(WRITING_PLUGINS, BUILDING_PANELS)

    fun names(): Set<String> = all.map { it.name }.toSet()

    fun read(name: String): Skill? = all.firstOrNull { it.name == name }
}
