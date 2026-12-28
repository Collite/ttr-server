// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.JsonNull
import org.tatrman.automation.workflow.DirectProcess
import org.tatrman.automation.workflow.SingleRecipe
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.Locator
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

/**
 * Whether the file of a workflow is one the compiler writes, under the key that belongs to it.
 *
 * The steps give every element the file can have: each is known by its id, and has the attributes, the text and the
 * elements in it that the compiler gives it. Whatever else is in the file refuses it, so a new form of the compiler's
 * needs a new version of this service. The forms are in docs/reference/units/automation.md.
 *
 * What is said of a file names the place in it and never what stands there.
 */
internal class WorkflowFileCheck private constructor(
    private val text: String,
    private val file: String,
    private val processKey: String,
    /** The steps of each process, by its key. */
    private val stepsOf: Map<String, List<WorkflowStep>>,
) {
    private val every = stepsOf.values.flatten()

    /** The names go into ids and expressions of the file, so what the file may hold follows from them. */
    private fun nameProblem(): String? {
        val (ends, others) = every.partition { it.kind in WorkflowStep.ENDS }
        return when {
            others.any { !isName(it.name) } -> "a step has a name that no step can have"
            others.any { step -> step.branches.orEmpty().any { !isName(it.branch) } } ->
                "a step has a branch with a name that no branch can have"
            ends.any { !checkNotNull(ENDS[it.kind]).matches(it.id.orEmpty()) } ->
                "an end has an id that no end can have"
            else -> null
        }
    }

    /** The compiler's own rule for the name of a step. */
    private fun isName(name: String?) =
        name != null && NAME.matches(name) && "__" !in name && name != "request" && !name.startsWith("ttr")

    private fun roundProblem(): String? =
        every
            .firstOrNull {
                it.kind == WorkflowStep.FOR_EACH && it.bodyProcessKey != "${processKey}__${it.name}"
            }?.let {
                "the key of a round is not made of the workflow's key and the loop's name"
            }

    /** The digits of the key are those of the file with zeros in their place. */
    private fun digitsProblem(): String? {
        val bare = processKey.dropLast(KEY_DIGITS)
        val zeros = bare + "0".repeat(KEY_DIGITS)
        val sum = Fingerprints.sha256(text.replace(processKey, zeros)).substringAfter(':')
        return when {
            // Two files could be one with the zeros in place.
            zeros in text -> "$file has the workflow's key with zeros for its digits"
            processKey != bare + sum.take(KEY_DIGITS) -> "the key of $file does not belong to what is in it"
            else -> null
        }
    }

    private fun formProblem(): String? = reading(text, file) { definitions(it) }

    // ---- the elements of the file ----

    private fun definitions(root: Node) {
        same(root, Form("definitions", mapOf("targetNamespace" to TARGET)), inner = true)
        val seen = mutableSetOf<String?>()
        for (process in root.children) {
            val key = process.id
            val steps = stepsOf[key]
            if (process.name != "process" || key == null || steps == null || !seen.add(key)) process.refuse(ELEMENT)
            process(process, key, steps)
        }
    }

    private fun process(
        node: Node,
        key: String,
        steps: List<WorkflowStep>,
    ) {
        same(
            node,
            Form("process", mapOf("id" to key, "isExecutable" to "true", "camunda:historyTimeToLive" to "P30D")),
            inner = true,
        )
        val loop = every.firstOrNull { it.bodyProcessKey == key }?.name
        if (loop != null) {
            elements(node, stepForms(steps) + frame("${loop}__start", "${loop}__f_start", "${loop}__done"))
            return
        }
        if (key != processKey) node.refuse(ELEMENT)
        val own = stepForms(steps) + frame("ttr_start", "ttr_f_start", "ttr_end")
        elements(node, WORKFLOW, own.keys)
        if (!node.children.map { it.id }.containsAll(WORKFLOW.keys)) {
            node.refuse("the process does not have all that every workflow has")
        }
        elements(node.children.first { it.id == STEPS }, own)
    }

    /** Each element in [scope] is one of [forms], by its id, and there once. */
    private fun elements(
        scope: Node,
        forms: Map<String, Form>,
        others: Set<String> = emptySet(),
    ) {
        val seen = mutableSetOf<String>()
        for (node in scope.children) {
            val id = node.id
            val form = forms[id]
            if (id == null || form == null || !seen.add(id)) node.refuse(ELEMENT)
            same(node, form, inner = form === WORKFLOW[STEPS], ids = forms.keys + others)
        }
    }

    /** Refuses [node] unless it is as [form] says. What is [inner] has elements that are looked at by themselves. */
    private fun same(
        node: Node,
        form: Form,
        inner: Boolean = false,
        ids: Set<String> = emptySet(),
    ) {
        if (node.name != form.element) node.refuse(ELEMENT)
        if (node.attributes.keys != form.attributes.keys) {
            node.refuse("an element has not the attributes the compiler gives it")
        }
        for ((name, value) in form.attributes) {
            val given = node.attributes[name]
            if (if (value == ANY_ID) given !in ids else given != value) {
                node.refuse("an attribute has not the value the compiler gives it")
            }
        }
        if (node.text.toString().let { if (form.text == null) it.trim() else it } != form.text.orEmpty()) {
            node.refuse("a text is not one the compiler writes there")
        }
        if (inner) return
        node.children.zip(form.children).forEach { (child, expected) -> same(child, expected, ids = ids) }
        if (node.children.size != form.children.size) {
            node.refuse("an element has not the elements in it that belong there")
        }
    }

    private class Form(
        val element: String,
        val attributes: Map<String, String>,
        val children: List<Form> = emptyList(),
        val text: String? = null,
    )

    /** An element of the file as it was read. A name of the engine's namespace begins with its prefix. */
    private class Node(
        val name: String,
        val line: Int,
        val attributes: Map<String, String>,
    ) {
        val id get() = attributes["id"]
        val children = mutableListOf<Node>()
        val text = StringBuilder()

        fun refuse(what: String): Nothing = throw OtherForm(line, what)
    }

    private class OtherForm(
        val line: Int,
        message: String,
    ) : SAXException(message)

    private class Reader : DefaultHandler2() {
        var root: Node? = null
            private set
        private val open = ArrayDeque<Node>()
        private lateinit var locator: Locator

        override fun setDocumentLocator(locator: Locator) {
            this.locator = locator
        }

        override fun startPrefixMapping(
            prefix: String,
            uri: String,
        ) {
            if (NAMESPACES[prefix] != uri) refuse("a namespace is not one the compiler writes there")
        }

        override fun startElement(
            uri: String,
            localName: String,
            qName: String,
            attributes: Attributes,
        ) {
            val node =
                Node(
                    if (uri == MODEL) localName else named(uri, localName),
                    locator.lineNumber,
                    (0 until attributes.length).associate {
                        val of = attributes.getURI(it)
                        val name = attributes.getLocalName(it)
                        (if (of.isEmpty()) name else named(of, name)) to attributes.getValue(it)
                    },
                )
            open.lastOrNull()?.children?.add(node)
            if (root == null) root = node
            open.addLast(node)
        }

        private fun named(
            uri: String,
            name: String,
        ) = "${NAMESPACES.entries.firstOrNull { it.value == uri && it.key.isNotEmpty() }?.key.orEmpty()}:$name"

        override fun endElement(
            uri: String,
            localName: String,
            qName: String,
        ) {
            open.removeLast()
        }

        override fun characters(
            ch: CharArray,
            start: Int,
            length: Int,
        ) {
            open.last().text.appendRange(ch, start, start + length)
        }

        override fun comment(
            ch: CharArray,
            start: Int,
            length: Int,
        ): Unit = refuse("the compiler writes no comment")

        override fun processingInstruction(
            target: String,
            data: String?,
        ): Unit = refuse("the compiler writes no processing instruction")

        override fun startCDATA(): Unit = refuse("the compiler writes no marked section")

        private fun refuse(what: String): Nothing = throw OtherForm(locator.lineNumber, what)
    }

    companion object {
        /** The service's own processes. They are parts of its release, and their keys have no digits. */
        val OWN_PROCESSES = setOf(SingleRecipe.PROCESS, DirectProcess.PROCESS)

        /** Of the file of a bundle: its steps are those of the manifest. */
        fun problem(
            piece: LoadedPiece,
            file: String,
        ): String? {
            val key = checkNotNull(piece.manifest.workflow).bpmn.processKey
            val check = WorkflowFileCheck(checkNotNull(piece.bpmn), file, key, piece.stepsOf)
            val digits = key.removePrefix("wf_${piece.name}_")
            // The key stands in the file, and the name in the key. Without its beginning the key would be taken for digits.
            val named = NAME.matches(piece.name) && digits != key && DIGITS.matches(digits) && !isReserved(key)
            return check.nameProblem()
                ?: "the key of its process is not one of the workflow ${piece.name}".takeUnless { named }
                ?: check.roundProblem() ?: check.formProblem() ?: check.digitsProblem()
        }

        /** Of a file without its manifest, as the engine has it: its steps are those it has activities and ends for. */
        fun problem(
            text: String,
            file: String,
        ): String? {
            var read: WorkflowFileCheck? = null
            val problem = reading(text, file) { read = of(text, file, it) }
            val check = read ?: return problem
            val own = check.processKey in OWN_PROCESSES
            val workflows = KEY.matches(check.processKey) && !isReserved(check.processKey)
            return "the key of $file is not one of a workflow".takeUnless { own || workflows }
                ?: check.nameProblem() ?: check.formProblem() ?: if (own) null else check.digitsProblem()
        }

        /** The key of the workflow in a file; null when it cannot be read. */
        fun keyOf(text: String): String? {
            var key: String? = null
            reading(text, "") { key = of(text, "", it).processKey }
            return key
        }

        /** A workflow's key of a reserved form is refused. */
        private fun isReserved(key: String) = RESERVED.containsMatchIn(key)

        private fun of(
            text: String,
            file: String,
            root: Node,
        ): WorkflowFileCheck {
            val main = root.children.firstOrNull { p -> p.children.any { it.id == STEPS } } ?: root.refuse(ELEMENT)
            val key = main.id.orEmpty()
            return WorkflowFileCheck(
                text,
                file,
                key,
                root.children.associate { process ->
                    val scope = process.children.firstOrNull { it.id == STEPS } ?: process
                    process.id.orEmpty() to scope.children.mapNotNull { stepOf(it, scope, key) }
                },
            )
        }

        /** The step that [node] is the activity or the end of; what belongs to a step has `__` in its id. */
        private fun stepOf(
            node: Node,
            scope: Node,
            key: String,
        ): WorkflowStep? {
            val id = node.id.orEmpty()
            val end = ENDS.entries.firstOrNull { it.value.matches(id) }?.key
            return when {
                end != null -> WorkflowStep(end, id = id)
                "__" in id -> null
                node.name == "serviceTask" -> {
                    val gate = "${id}__gate_branch_"
                    val branches = scope.children.mapNotNull { it.id }.filter { it.startsWith(gate) }
                    WorkflowStep(
                        WorkflowStep.CALL,
                        id,
                        branches = branches.map { WorkflowBranch(JsonNull, it.removePrefix(gate), emptyList()) },
                    )
                }
                node.name != "callActivity" -> null
                node.children.any { it.name == ROUNDS } ->
                    WorkflowStep(WorkflowStep.FOR_EACH, id, bodyProcessKey = "${key}__$id")
                else -> WorkflowStep(WorkflowStep.DO, id)
            }
        }

        /** What is wrong with the file as [look] finds it, or before it can. */
        private fun reading(
            text: String,
            file: String,
            look: (Node) -> Unit,
        ): String? {
            if (!text.startsWith(FIRST_LINE)) return "$file does not begin as the compiler begins it"
            val reader = Reader()
            try {
                parsers().newSAXParser().run {
                    setProperty("http://xml.org/sax/properties/lexical-handler", reader)
                    parse(InputSource(StringReader(text)), reader)
                }
                look(checkNotNull(reader.root))
            } catch (e: OtherForm) {
                return "$file, line ${e.line}: ${e.message}"
            } catch (_: SAXException) {
                return "$file is not BPMN"
            }
            return null
        }

        private const val MODEL = "http://www.omg.org/spec/BPMN/20100524/MODEL"
        private const val TARGET = "http://tatrman.org/ttr-w"
        private const val FIRST_LINE = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        private val NAMESPACES =
            mapOf(
                "" to MODEL,
                "xsi" to XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI,
                "camunda" to "http://camunda.org/schema/1.0/bpmn",
            )
        private const val ELEMENT = "an element is not one the compiler writes there"

        /** The value of an attribute that names another element: any id its process can have. */
        private const val ANY_ID = " "

        private const val STEPS = "ttr_steps"
        private const val ROUNDS = "multiInstanceLoopCharacteristics"
        private const val KEY_DIGITS = 12
        private val DIGITS = Regex("[0-9a-f]{$KEY_DIGITS}")

        private const val LETTERS = "a-zA-Z_\\u00C0-\\u024F"

        /** Letters of the language that no id in XML holds; the compiler takes them in no name of a workflow or a step. */
        private const val NO_LETTERS =
            "\\u00D7\\u00F7\\u0132\\u0133\\u013F\\u0140\\u0149\\u017F" +
                "\\u01C4-\\u01CC\\u01F1-\\u01F3\\u01F6-\\u01F9\\u0218-\\u024F"

        /** A name of the language, as long as the compiler takes one. */
        private const val NAMED = "[$LETTERS&&[^$NO_LETTERS]][0-9$LETTERS&&[^$NO_LETTERS]]{0,63}"
        private val NAME = Regex(NAMED)
        private val KEY = Regex("wf_${NAMED}_[0-9a-f]{$KEY_DIGITS}")
        private val RESERVED = Regex("_[0-9a-f]{$KEY_DIGITS}__")
        private val ENDS = mapOf(WorkflowStep.RETURN to Regex("ttr_return_[0-9]+"), "fail" to Regex("ttr_fail_[0-9]+"))

        /** A bundle is looked at by several replicas and requests at once, and a factory is not made for that. */
        private fun parsers(): SAXParserFactory =
            SAXParserFactory.newDefaultNSInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            }

        private fun flow(condition: String? = null) =
            Form(
                "sequenceFlow",
                mapOf("id" to ANY_ID, "sourceRef" to ANY_ID, "targetRef" to ANY_ID),
                listOfNotNull(condition?.let { expression("conditionExpression", it) }),
            )

        private fun expression(
            element: String,
            text: String,
        ) = Form(element, mapOf("xsi:type" to "tFormalExpression"), text = "\${$text}")

        private fun service(id: String) =
            Form(
                "serviceTask",
                mapOf("id" to id, "camunda:asyncBefore" to "true", "camunda:delegateExpression" to "\${ttrStep}"),
            )

        private fun start(id: String) = Form("startEvent", mapOf("id" to id))

        /** An end, and what it calls: the run is done, or it ends for a reason. */
        private fun end(
            id: String,
            call: String = "done(execution)",
        ): Form {
            val listener =
                Form("camunda:executionListener", mapOf("event" to "start", "expression" to "\${ttrRuns.$call}"))
            return Form("endEvent", mapOf("id" to id), listOf(Form("extensionElements", emptyMap(), listOf(listener))))
        }

        private fun ended(
            how: String,
            where: String,
        ) = "end(execution, '$how', '$where')"

        /** The beginning of the steps of a process, and their end. */
        private fun frame(
            start: String,
            flow: String,
            end: String,
        ) = mapOf(start to start(start), flow to flow(), end to end(end))

        /** What every workflow has around its steps. */
        private val WORKFLOW =
            mapOf(
                "ttr_begin" to start("ttr_begin"),
                "ttr_f_begin" to flow(),
                STEPS to Form("subProcess", mapOf("id" to STEPS)),
                "ttr_f_finish" to flow(),
                "ttr_finish" to Form("endEvent", mapOf("id" to "ttr_finish")),
                "ttr_expired" to
                    Form(
                        "boundaryEvent",
                        mapOf("id" to "ttr_expired", "attachedToRef" to STEPS, "cancelActivity" to "true"),
                        listOf(
                            Form(
                                "timerEventDefinition",
                                mapOf("id" to "ttr_timer", "camunda:exclusive" to "false"),
                                listOf(expression("timeDuration", "ttr_deadline")),
                            ),
                        ),
                    ),
                "ttr_f_too_late" to flow(),
                "ttr_too_late" to end("ttr_too_late", ended("deadline", "")),
            )

        private fun stepForms(steps: List<WorkflowStep>): Map<String, Form> =
            steps
                .flatMap { step ->
                    when (step.kind) {
                        WorkflowStep.RETURN -> listOf(step.id to end(step.id.orEmpty()))
                        in WorkflowStep.ENDS ->
                            listOf(
                                step.id to end(step.id.orEmpty(), ended("fail", step.id.orEmpty())),
                            )
                        else -> stepForms(step, step.name.orEmpty())
                    }
                }.associate { (id, form) -> id.orEmpty() to form }

        /** The activity of a step, and the gateway behind it, which looks at how the step ended. */
        private fun stepForms(
            step: WorkflowStep,
            name: String,
        ): List<Pair<String, Form>> {
            val gate = "${name}__gate"
            val loop = step.kind == WorkflowStep.FOR_EACH
            return listOf(
                name to if (step.kind in WorkflowStep.CALLING) called(step, name) else service(name),
                "${gate}_in" to flow(),
                gate to Form("exclusiveGateway", mapOf("id" to gate, "default" to "${gate}_ok")),
                "${gate}_ok" to flow(),
                "${gate}_failed" to flow("ttr_${name}_outcome == 'failed'"),
                "${gate}_end" to flow("ttr_${name}_outcome == 'end'"),
                "${name}__failed" to end("${name}__failed", ended("step", name)),
            ) +
                step.branches.orEmpty().map {
                    "${gate}_branch_${it.branch}" to
                        flow("ttr_${name}_branch == '${it.branch}'")
                } +
                if (loop) {
                    listOf("${name}__f_close" to flow(), "${name}__close" to service("${name}__close"))
                } else {
                    emptyList()
                }
        }

        private fun called(
            step: WorkflowStep,
            name: String,
        ): Form {
            val handedOn = Form("camunda:in", mapOf("businessKey" to "\${execution.processBusinessKey}"))
            val rounds =
                Form(
                    ROUNDS,
                    mapOf(
                        "isSequential" to "true",
                        "camunda:collection" to "\${ttrSets.of(execution)}",
                        "camunda:elementVariable" to "ttr_item",
                    ),
                )
            val loop = step.kind == WorkflowStep.FOR_EACH
            return Form(
                "callActivity",
                mapOf(
                    "id" to name,
                    "calledElement" to if (loop) step.bodyProcessKey.orEmpty() else "\${ttrRuns.called(execution)}",
                    "camunda:variableMappingDelegateExpression" to "\${ttrRound}",
                ),
                listOfNotNull(Form("extensionElements", emptyMap(), listOf(handedOn)), rounds.takeIf { loop }),
            )
        }
    }
}
