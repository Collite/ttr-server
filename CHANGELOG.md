# Changelog

All notable changes to what this repo **publishes** are recorded here: the
`ttr-nlp` and `ttr-sqlalchemy` PyPI wheels, the `org.tatrman:*` Kotlin artifacts cut from
`shared/libs/kotlin`, and the wire contracts in `shared/proto` that deployed
consumers speak. Internal refactoring is out of scope; a change that a consumer
outside this repo could notice is in.

> **This file starts at NLS-P4** (2026-08-11). Everything before it is in the git
> history and in `project/`'s per-effort trackers, which stay the place where the
> *reasoning* lives — a changelog answers "what changed for me", not "why". Format
> follows `tatrman`'s, deliberately: two repos in one ecosystem with two changelog
> conventions is a small tax paid on every release.
>
> While versions are `< 1.0.0`, minor bumps may contain breaking changes.

## Unreleased

- **`charon`: copies of PostgreSQL tables and views can hold rounded amounts. Look for them, and make them again.** Every version so far
  rounded each amount to a whole number, without an error or a warning, when it read a column that is `numeric` without digits, or one that a
  view computes, such as `SUM(amount)`: 1234.56 arrived as 1235. A `numeric(24,4)` column of a table was copied right. The
  [reference](docs/reference/units/charon.md#decimals-of-a-table) has a query that lists the columns concerned. Copies of them in a
  database, in object storage, in Redis or in a worker session are wrong if an amount had decimals.
  - **Now such a column keeps up to 18 decimals,** fewer only beside amounts of more than 20 digits before the point. Where amounts
    are rounded, the answer has the warning `numeric_scale_rounded`, with the column and the number of decimals that were kept.
  - **Copy such a table with `REPLACE` once.** An `APPEND` to an older copy is refused when the new amounts have decimals, for the
    column there is `NUMERIC(38,0)`. Its fingerprint changes too: a move with the older `expected_schema_fingerprint` is refused.
  - **The type of such a column follows its amounts.** While all of them are whole, it stays 38 digits without decimals, as before. With the
    first amount that has decimals, the type and the fingerprint change. Where you append day by day or compare fingerprints, set the digits
    yourself: `numeric(38,4)` in the table, or `SUM(amount)::numeric(38,4)` in the view.
  - **An amount that no type can keep ends the move with the new code `decimal_too_large`,** and nothing is written. It was
    `endpoint_unavailable`, which asks for a repeat.
  - `numeric(3,5)`, `numeric(60,45)` and `numeric(5,-2)` lost decimals or were refused. They are copied right.
  - **A move or a `Describe` of such a table takes longer:** the table or view is read once more, to see what its amounts need.
  - `APPEND` takes a decimal into every column that keeps its decimals, such as `NUMERIC(18,2)` into `NUMERIC(38,4)`. The two had to be the
    same. An amount that is too large for the column is refused by the database with `write_refused`.
- **`transfer-core`: `CharonError` has a new case, `DecimalTooLarge`.** A `when` over all cases without an `else` needs it.
- **MCP tools: an unexpected error no longer shows the words and the class of the exception.** The caller reads `An unexpected error.` and a
  number, and the log of the server has the exception in the line with the same number. In the result `error` is this sentence, always the
  same, `number` is new, and `message` and the text have both; `errorCode` stays `EXECUTION_ERROR`. This holds for `docwh-mcp`,
  `grounding-mcp`, `lex-matcher-mcp`, `meta-mcp`, `nlp-mcp` and the tools of `resolver`, for what their tools do not catch themselves. A 500 outside of a tool,
  from `/ready` for example, has the same sentence, `type` is always `InternalServerError`, and `number` is new there as well; `query-mcp` has this part too.
  - **A wrong argument is refused in words that say what to send.** Until now these calls ended as an unexpected error, and
    `errorCode` was `EXECUTION_ERROR`. It is `INVALID_ARGUMENT` for:
    - **`docwh-mcp`:** `library.getPage`, `library.getSource`, `library.getAnnotation` and `library.getUnit` without `notebookId`, `library.getConcept`
      without `qname`; in every tool that takes one of these two, an object or a list in its place; in the three list tools an object as a filter, and a `null`
      or a list within its list. `error` is `INVALID_ARGUMENT` too, as in the tool's other refusals, and the words are in `detail`. **Who shows these answers over HTTP**, as the Studio
      does, answers 400 to them in place of 502.
    - **`grounding-mcp`:** an object or a list as `spanText` or `text`, and in `ground_time` and `scan_time` a `context` that is not an object, or an object or a
      list as `context.referenceDatetime`.
    - **`lex-matcher-mcp`**, `match`: a `limit` that is not a whole number, and an object or a list as `name`, `category`, `algorithm` or `limit`.
    - **`nlp-mcp`**, `analyze`: `ops` that is not a list of texts, `engineHints` that is not an object, and an object or a list as `text`, `language` or `mode`.
    - **`resolver`**, `definition.render:v1`: `columns` with something other than texts.
  - **`resolver`, `resolve.bind:v1`:** a resume token that is refused has the code `RG-RES-002`, as in the `statement.*` and `assertion.*` tools, and the words that
    the gRPC service says. When the kernel could not be asked about the chosen option, the answer says to try again.
  - **An argument that is `null`** counts as left out in `nlp-mcp` and `lex-matcher-mcp`, and in `docwh-mcp` where a tool needs `notebookId` or `qname`; it was read as the word `null`.
  - **For your own tools** `org.tatrman:ktor-configurator` has `ToolArgumentException`, readers for arguments and `UnexpectedError`. More in the
    [reference](docs/reference/libraries.md#tool-errors).
- **All Kotlin services and MCP tools: a process that has lost its HTTP server ends with the exit code 4.** The log has one line at `ERROR` that
  begins with `The server is lost`, and Kubernetes starts the container again. A stop by signal keeps its code 143, a failed start its 1 and
  the end of memory in `automation` its 3. The library
  `org.tatrman:ktor-configurator` has the function for it, `serveUntilStopped()`. More in the [reference](docs/reference/libraries.md#exit-codes).
- **`resolver`: a value label is found in another case, under the entity that the question names.** „Kolik stížností na kvalitu
  máme?“ now meets the complaint type `Kvalita`, and „ztracených zákazníků“ the customer's status `Ztracený`; the words stayed open,
  and the count was of everything. Labels of several words are found as they are written („faktur po splatnosti“). `neúspěšných` never
  meets `Úspěšný`, and `aktivnějších` never `Aktivní`. **After the update** a label's text that two attributes of the entity
  have is asked about, where the word was left open until now. **And under a negated verb no value label is bound any more**,
  as written neither: in „Kolik stížností na doručení nemáme?“ the word `doručení` stays open, where it was taken for the complaints
  that are about delivery. The same holds for what a question excludes („bez“, „kromě“, „mimo“, „vyjma“, „s výjimkou“, „až na“, „ne“), for what
  it groups by („podle doručení“) and for `jiné` before a noun. The words are in `frame-roles.conf`; a copy of your own without the
  new lists keeps ours. `resolve.gate` is unchanged and still confirms such a label when a caller hands the word back. Not found yet: a label of several words in another case, one with a word in it that is a name of its own, as
  `prodejny` in „vlastní prodejny“, and an adjective whose label is not masculine („otevřených faktur“). No setting and no change of the model. More in the
  [overview](docs/overview/resolver-slots-and-equivalence.md#a-word-is-looked-up-among-the-value-labels-of-its-entity).
- **`translate`: some questions gave wrong rows without an error until now.** The SQL is written by `ttr-translator` 0.18.0. **Look at reports that
  were made with questions like these:**
  - **An optional filter that was left empty** gave no row: `{p} IS NULL OR quantity = {p}`. It gives every row.
  - **A whole number beside a number with decimals** lost the decimals: `CASE WHEN quantity > 5 THEN quantity ELSE 4.7 END` gave 4 for 4.7. The
    same goes for `COALESCE`, `GREATEST`, `LEAST` and `UNION ALL`, and for a limit such as `quantity * 0.1 < 0.47`, which was asked as `< 0.4`.
  - **A sort by a name that two columns have** was by the other one, and with a `LIMIT` other rows came: `SELECT id, price / quantity AS price FROM
    sales ORDER BY price / quantity DESC LIMIT 3`.
  - **A check of a cast for an empty value** was lost: `COALESCE(CAST(x AS FLOAT), 0)` stayed empty, and gives 0.

  A decimal in an answer can have up to 38 digits, where it had 19, and `CAST(amount AS DECIMAL(24, 4))` no longer ends with "numeric field overflow"
  for a large amount. All of it is in the [translator's changelog](https://github.com/Collite/ttr-core/blob/translator/v0.18.0/CHANGELOG.md).
  **Still wrong, as in earlier versions:**
  - **An exact amount beside something else is computed as a `float`** and keeps about 15 digits: `COALESCE(amount, 0)`, `SUM(COALESCE(amount, 0))`,
    `GREATEST(amount, quantity)`, `CASE … THEN amount ELSE quantity END`, and a `UNION ALL` of the two. `SUM(COALESCE(amount, 0))` can differ from
    `SUM(amount)` in the last digits, so a check of two sums can fail. **On PostgreSQL write `SUM(CASE WHEN amount IS NULL THEN 0 ELSE amount END)`
    in place of `SUM(COALESCE(amount, 0))`.** In `CASE … THEN CAST(amount AS DECIMAL(24, 4)) ELSE amount END` an amount with more than 15 digits
    before the point was an error; now it comes rounded to about 15 digits.
  - **An average of whole numbers over a window** on PostgreSQL, `AVG(quantity) OVER (…)`, is cut to a whole number. Write
    `AVG(CAST(quantity AS FLOAT)) OVER (…)`.

  **Update in this order, in one sitting:** `query`, every pod of `translate`, `worker-postgres`, `query-mcp`, `metadata`. Then send `POST /refresh` to
  each pod of `query` or restart it, for it keeps the old SQL's plans for up to 60 minutes. With the new `worker-postgres` beside the old
  `translate`, or the other way round, a question with an empty date or decimal can end with an error. **Back:** `query-mcp` first, then
  `worker-postgres`, then `translate`, and the plans again.
- **`query`, `query-mcp`: an empty value without a type gets that of the column beside it.** A bare `null` in the `parameters` of the tools `query` and
  `compile` was sent as a text, so PostgreSQL refused it beside a number, a date or a `boolean`. Now `query` reads the type from the plan. It takes
  `decimal` for every number that is not whole, for an empty `float` beside an exact number makes PostgreSQL round that number to about 15 digits.
  - **Declare the type of a date in an optional filter,** `{p} IS NULL OR sold_on = {p}`: it ends with an error otherwise, as until now.
  - **Declare it in `COALESCE({p}, amount)`,** where nothing names one: the amounts come back as texts otherwise. Until now they were empty. A sum
    of them, `SUM(COALESCE({p}, amount))`, ends with an error for an amount with more than 19 digits before the point. **SQL Server cuts such
    texts without an error:** a `money` or `smallmoney` keeps two digits after the point, a `float` six digits in all, so a sum over `money`
    gives 12.85 for 12.8456.
  - **Declare it for a parameter beside a whole number and a decimal,** `quantity = {p} OR amount = {p}`; `decimal` stands beside both.
  - **On SQL Server** an empty whole number is sent as a `bigint`, so a column such as `CASE WHEN {p} IS NOT NULL THEN {p} ELSE quantity END` is a
    `bigint` where it was an `int`. The values are the same.
  - In the answer of `compile` the `type` of a bare `null` is empty, where it was `text`.

  It needs the new `translate` and `worker-postgres`. More in the [reference](docs/reference/units/query.md#behaviour).
- **`worker-postgres`: an empty parameter of any type can stand beside a column of its type.** The worker knew `int`, `float`, `bool` and
  `datetime` and sent every other empty value as text. So a filter with an empty `date`, `timestamp`, `decimal`, `numeric`, `integer`, `bigint`,
  `long`, `double`, `real` or `boolean` ended with "operator does not exist", and the names in capitals did too. **After the update** an empty
  number or `boolean` of these names beside a column of **texts** ends with that error, as one with a value does already; it found no rows
  until now. Declare such a parameter `text`. An empty number or `boolean` where a date is expected, `CAST({day} AS date)` or
  `COALESCE(sold_on, {day})`, ends with "cannot cast type bigint to date" or a like error: declare it `date`. And `SELECT {share} AS share`
  with an empty number or `boolean` gives a column of numbers or of yes/no values; it was a column of texts. An empty `float`, `double` or `real`
  goes as a `numeric`: in `COALESCE({p}, amount)` an empty `float` cut an exact amount to about 15 digits. More in the [reference](docs/reference/units/worker-postgres.md#interfaces).
- **`validate`: a collation, a type or a table hint in a question has to be a plain name.** Another one is refused with `name_not_plain`,
  and the message says which of the three it is. A collation may have letters, digits and `_`. **After the update** these are refused too:
  in `CONVERT` and `TRY_CONVERT` a type of your own, and a style that is not a written number; in `WITH (…)` a comment, an index name with
  signs other than A to Z, digits and `_` that is not in brackets, and two hints without a comma between them when one of them has options.
  More in the [reference](docs/reference/units/validate.md).
- **`metadata`: the warnings of the strict report are in the log and in the issues of `/status`.** They were dropped, so nobody was told of a
  name that one text defines twice, which is to become an error in a later version. The model is served as before. **After the update**
  look in the log for `will be an error in a later version` and correct what those lines name: that version refuses such a model. With
  `METADATA_STRICT_SWAP=false` there is no report and no such warning. More in the
  [reference](docs/reference/units/metadata.md#model-loading).
- **`automation`: the golden cases of recipes and workflows can be checked by the service.** `POST /automation/checks` runs the cases of a
  preview's or of the served bundle's pieces, of those that are named or of all that differ from `main`, in their texts, in their cases or in
  the compiler that built them, and `GET
  /automation/checks/{checkId}` says which passed and how the others differ. So after an update of the compiler `withoutCases`
  names every recipe and workflow that has no case, and `ttrp checks` does not end with 0 until each has one. Every read, write and
  question to an LLM is answered from the case, so nothing leaves the service. Both are for a role in the new setting `ops.checkRoles` (`AUTOMATION_OPS_CHECK_ROLES`), which
  is empty: nobody may until you set it. More settings: `checks.parallel`, `checks.caseTimeout`, `checks.maxCaseBytes` and
  `checks.maxFileBytes`. **Update with all replicas stopped (`Recreate`)**: a replica of an older version would take a check's run for one
  that nobody ends. More in the [reference](docs/reference/units/automation.md#a-check-of-golden-cases).
- **`automation`: a check measures how an LLM call does on its golden set.** It asks an LLM about every text of the set as a run would, and
  `scores` of the check says how many were answered as expected and what was wrong with the others, without any text of the set. The
  texts go to a model that an approved call asks already, and to another one only when the check names the call. New settings:
  `checks.maxScoreCases`, `checks.scoreTimeout` and `checks.scorePerMinute`. More in the
  [reference](docs/reference/units/automation.md#the-golden-set-of-an-llm-call).
- **`automation`: a check can measure LLM calls beside what has changed.** `POST /automation/checks` takes `measure` in place of `pieces`:
  `[{"llmCall": "order_remark_type", "model": "small-7"}]`. The golden sets of these calls are measured too, changed or not, and their
  texts may go to the model that is named, approved or not. What a finished check has measured of them is not sent again: the score
  has `checkId`, the check that it is from. So the first change of a new installation can have the score that an approval needs without
  naming all its pieces. More in the [reference](docs/reference/units/automation.md#a-check-of-golden-cases).
- **`automation`: a change can be approved on its preview, before it is merged.** `POST /automation/approvals` approves a piece as `main` or a preview
  serves it, when the check of its golden cases has passed; `GET /automation/approvals/needed` says what a slot has without an approval, with the
  check and the scores of each piece and whether an approval of it was withdrawn; `GET /automation/approvals` who approved what, and `POST
  /automation/approvals/{id}/withdraw` takes one back. Both writes are for people with a role in the new setting `ops.approveRoles`
  (`AUTOMATION_OPS_APPROVE_ROLES`), which is empty: nobody may until you set it. The descriptor says in `pieces` whether each piece is approved. **An
  approval now stays with its fingerprint:** a new one no longer supersedes the earlier ones, by the development route neither, so a text that is put
  back runs at once, and **what must never run again has to be withdrawn**. What an earlier version superseded stays so. In the view `approvals`
  several rows of one object can be `approved`, and `status` can be `withdrawn`: look at what reads it. **Update with all replicas stopped
  (`Recreate`)**: a replica of an older version would still supersede. More in the [reference](docs/reference/units/automation.md#an-approval).
- **`translate`, `validate`, `metadata`: a binding may write the package and the kind of what it names,** as in `shop.er.entity.sale` and
  `shop.db.dbo.table.t_sale`. With a kind the table was not found; with a package, an attribute over an expression made every query of its
  entity fail, and `indexed_only` missed the column. A filter over a view works with a package too.
  **An entity or an attribute that is bound to two different things is no longer read.** Until now one of the bindings counted, without a
  word. A query of such an entity is refused with `entity_unmapped`, and such an attribute is an unknown column. The load warns of both,
  and where two packages declare the table of a binding. **Before the update,** look for `meta/binding-ambiguous` in the issues of
  `/status` on a test estate that runs `metadata` 0.20.0, and keep one binding. More in the
  [reference](docs/reference/units/metadata.md#model-loading).
- **`automation`: a client is sent the result of its run.** A `callback` in a request was only recorded; now the result goes to its address
  when the run has ended, as a `webhook` or as a message to a Camunda 7 process (`callback_format`). It comes at least once, with the same
  `X-Ttr-Delivery` each time, and is tried for `callbacks.windowHours` (24). **An address with a query is now refused**, `422
  callback_address_not_allowed` with `detail.reason` `query`, and a `callback_addresses` entry with one allows nothing. So is a
  request without a `correlation` from a client with `camunda7_message`: `400 bad-request`. **Before the update** set the value of each
  client's `callback_credential` in `credentials` and name it in the new setting `callbacks.credentials`: a client whose credential is
  not there is not called back, and the refresh warns. Let the addresses through where a network policy limits what leaves the pod.
  Runs that end on an older version are not sent, nor is one that began there with such an address or without that `correlation`. More in
  the [reference](docs/reference/units/automation.md#the-callback).
- **`translate`: a question in TransDSL or in the DataFrame DSL goes through the same steps as one in SQL.** This holds from the version
  after 0.12.0.
  **A TransDSL question over several tables can give fewer rows.** Its tables are joined by the one foreign key between them, as
  `FROM paper, salary` in SQL is: with these two in `core` and `amount > 100` as the `filter` the answer had every paper beside every such
  salary, and now it has each paper beside its own. Without a foreign key the rows stay, and the answer has the warning `JOIN_NO_RELATION`,
  which is new for these questions; with several it is `JOIN_AMBIGUOUS_RELATIONS`. A question on entities was joined by the model already.
  - Such a question that is stated on tables and reads an entity, by itself or through a stored query, is refused with `schema_mixed`:
    state the schema `er`. [query-mcp](docs/reference/units/query-mcp.md)'s `compile` takes a question without `source_schema` as one on
    tables.
  - Where a rule has a `mask` it is answered, so there is no need any more to ask in SQL. A rule on the rows of an entity holds in an
    entity that is made from it by a stored query, as for SQL.
  - A stored query in TransDSL or in the DataFrame DSL that reads another stored query is refused with `schema_mixed` in a question on
    tables. Write it in SQL.
  - A plan inside such a question is taken without `expanded_from`, as `query` takes a plan that a caller sends.
  - An unknown table, column or function is refused with `rel_node_schema_resolution_failed`, before the question reaches a worker.
  - These are the codes of `translate` and of `compile`. `query` says `translator_rejected` for both, with the same text.
  - More in the [reference](docs/reference/units/translate.md).
- **`validate`: a column rule holds where the table is read.** With `mask` a filter, a join, a sort, a group and an aggregate go by the
  rule's value, as the answer does; without a `mask-value` it is a NULL of the column's type. The page now also says what `deny` does to
  the other columns of a table, and what a rule on a column of an entity does not cover.
  **Before the update** look at your rules with `mask`, and write each `mask-value` in the type of its column: a text in place of a number
  is shown, but a sum over it is refused. SQL Server refuses a question that groups or sorts by a masked column. **Ask in SQL where a rule
  has a `mask`:** a question in TransDSL or DataFrame DSL on such a table is refused now, with `plan_part_unknown`. On an entity whose
  table has the rule it goes on.
  **Update `validate` before `translate`, or both together:** a caller under a rule is refused a plan with a part that `validate` does not
  know, with the same new code. More in the [reference](docs/reference/units/validate.md#column-rules).
- **`query`: a plan that a caller sends is taken without `expanded_from`.** That field is `translate`'s to set.
- **`query`: large requests that come at the same time are taken as far as the heap has room for them.** A `Run` or a `Compile` of 256 KiB or
  more that finds no room is not read and is answered at once with `query_unavailable`: nothing has run, and it can be sent again.
  `automation` does so by itself for the writes of a step. New setting: `QUERY_LARGE_REQUESTS_HEAP_PERCENT` (75), what they may need
  together, in percent of the heap; with the chart's values it is about 12 MiB of messages. More in the
  [reference](docs/reference/units/query.md#room-for-large-requests).
- **`automation`: a `decide` that sends its verdicts again waits 7.5 seconds at most.** Each wait was twice as long as the one before,
  without an end: a write that `query` had no room for could wait 51 seconds while the room was free. Now the waits grow up to 5 seconds,
  and each is up to half as long again, by chance, so steps that were refused together do not come back together. The same holds for a
  read of a `decide` that has no token yet. A query step and the call of a procedure get only the part by chance, for there `retry` ends
  the sending. **A database that is away is asked more often:** every 5 to 7.5 seconds by each step that waits. More in the
  [reference](docs/reference/units/automation.md#the-verdict-table).
- **`translate`, `metadata`: on PostgreSQL a table is written with the schema that the model binds it to.** Such a table no longer has
  to be on the connection's search path. A view of the model (`def view`) is still written by its name alone, so keep its schema on the
  search path. A table whose schema is not bound keeps its bare name. **Before the update,** and update `translate`, `metadata` and
  `validate` together:
  - **Look at `db-schema` in `modeler.toml`:** it must be the schema's name in the database, letter by letter. A wrong one was ignored
    before; now the table is not found.
  - **The binding holds on every connection, in reads and in writes.** Where one model serves several connections and their
    `default-schema` or search path chose between copies of the tables, all of them now use the schema of the binding: leave that schema
    unbound there, or give each copy a model of its own.
- **`automation`: a replica whose memory has run out ends itself and is started again.** The step failed already and the service went on, but a
  connection could be dead without a word, and later calls hung. Now the replica lets its steps in flight end, as after a stop signal, and
  exits with the code 3; its log has one line at `ERROR`. **An operator sees restarts where there were none.**
  Also, `/ready` answers `503` from the moment at which a replica stops, after a stop signal too.
- **`validate`, `automation`: an estate can say, on a rule for a schema, that none of its connections opens in that schema.** More in the
  [reference](docs/reference/units/validate.md#a-schema-in-which-no-connection-opens).
- **`translate` takes a new model with the next call, and no longer after an interval.** More in the
  [reference](docs/reference/units/translate.md#a-new-model). What an operator can notice:
  - **`translate` needs `metadata` for each call,** as `validate` does. Without it, and before the first model is loaded, a call is refused
    with `UNAVAILABLE`; before, it was answered from the model held so far, or from a built-in one.
  - **The workers answer `translator_unavailable`** when `translate` is not reached or has no current model. It was
    `worker_execution_failed`. Nothing has been sent to the database, so the request may come again.
    `automation` says of a step that ended so: "the question could not be translated just now; it can be asked again".
  - **All rows of one write are written from one model.** For this `UnparseRequest` and `UnparseResponse` have the new field `model_name`.
  - **What it costs.** The translation of a question takes 0.3 to 0.9 ms longer, and 1.2 to 2.6 ms when ten callers ask at once (on a
    laptop, without a network). One replica of `translate` with one processor translates a third to a half fewer questions in a second:
    with many callers give it another one.
  - **Update `worker-postgres` and `worker-mssql` before `translate`.** For an older worker `translate` asks `metadata` for each row of a
    write: the statements of 9,999 rows then take 2 seconds and not 1.
- **`translate` writes the SQL of a question from the model that the question was compiled with, and asks `metadata` less often.** More in
  the [reference](docs/reference/units/translate.md#a-new-model). What an operator can notice:
  - **`metadata` is asked once for the translation of a question,** or twice where no rule on tables is loaded. While
    every call asked, as the entry above on the new model says, it was two to four times.
    The translation of a question is 0.1 to 0.7 ms shorter than then, and with ten callers at once one replica translates 5 to 12 % more
    questions in a second (on a laptop, without a network).
  - **A question can be refused with `translator_unavailable` when the model changes while the question is on its way.** Nothing has been
    sent to the database, and it may come again. While `metadata` itself is updated this can last some seconds.
  - **Run `validate` and `translate` of one release.** Until they are, `translate` can take the current model, and its log says so.
  - **New fields:** `checked_model` in `ValidateResponse`, `DispatchRequest`, `ExecuteRequest` and `UnparseRequest`, and
    `model_identity` in `ParseRequest`. A client that calls `validate` and `translate` itself should hand `checked_model` on.
- **`validate`: a rule for a schema holds for every schema of the database that the model binds its tables to.** A caller under it
  gets `relation_undecided` for a relation of another schema that leads there. More in the
  [reference](docs/reference/units/validate.md#the-schema-of-a-rule-in-the-database).
- **`automation`: the package `automation.ops` has the operator's lists.** Ten stored queries: writes that are not confirmed, runs that
  failed or are partial, approvals that are needed, results that were not delivered, runs past their deadline, runs by origin and by key,
  counts, and refused requests. The entities `step`, `effect`, `decision`, `callback` and `admission_refusal` are new, and each entity but
  `deployment` is bound to a view of the ledger. **Before you load it,** take the offered policies again, for they have a rule for each
  entity, remove a binding of your own for `run`, and rename an entity of your own that has one of these names. **If it is loaded
  already,** from an earlier version, update in the order that the [reference](docs/reference/units/automation.md#the-operators-lists)
  gives.
- **`automation`: the ledger keeps the key of a decision and of a refused request.** With `verdicts.sink: door`, the default, it had no row
  for a verdict; now `automation.verdict_rows` has one, without the values. A refused request keeps its key in
  `automation.admission_refusals`, as far as it could be read. The reference has a list of
  [every place that keeps a key](docs/reference/units/automation.md#where-a-candidates-key-is-kept), for whoever has to delete one.
  The update builds four indexes on `automation.runs` and `automation.effects`; no run is written meanwhile.
  **Update with all replicas stopped (`Recreate`).**
- **`automation`: a run's protocol is deleted when its time is over.** Until now the way to it closed `retention.protocolDays` (400) after the
  run's end, and the rows stayed for good. Now they are deleted, and with them what each step gave back and what a target said. The run,
  its result, its effects and its verdicts stay. **Look at the number before the update:** nothing brings a protocol back but a
  backup. The first start deletes nothing for seven days, and neither does a new number, also no refused request and no run of a check;
  the log says at each start how many protocols are due and from when they go. Where a law says after how many days one has to be gone, set the number at least seven days
  lower. The gauge `automation_protocols_due` is new. The status of a run of an older version no longer says how many rows each route had,
  once its protocol is gone. The update builds an index on `automation.runs`; no run is written meanwhile.
  **Update with all replicas stopped (`Recreate`).** More in the
  [reference](docs/reference/units/automation.md#when-a-protocol-is-deleted).
- **`automation`: the view `approvals` is read-only in the database, whichever user reads it.**
- **`automation`: a step of a workflow can ask an LLM, and a write can wait for a person's approval.** A `call` of an operation of
  the kind `llm` is performed, with the gateway, the limits and the approval of a recipe's LLM calls. A write that the compiler marks
  with `approval: required` is not sent: the run ends there, in a loop only the round, and the result has the effect `needs_approval`
  with the operation and the values. Both were refused with `501 workflow_not_supported` before. A client that reads `effects` has
  to know the new effect.
- **`automation`: a workflow's graph and the running instances can be read.** `GET /automation/workflows/{name}/graph` answers the steps and
  what leads from one to another, for what is served, for a preview, or for the bundle of a run. `GET /automation/instances` lists the runs with
  the step each is in, and `GET /automation/instances/{runId}` answers one with its steps. They are for a role in `ops.roles`; a person
  also sees the graph of their own preview. A migration builds two indexes on the table of runs.
  **Update with all replicas stopped (`Recreate`).**
- **`automation`: the table of a rule set can be read.** `GET /automation/rule-sets/{name}/table` answers the inputs, the columns, the rows and
  the routes that a rule set decides by, of the same bundles and for the same people as a workflow's graph. The compiler writes them
  from 0.23.4 on. For recipes that were compiled before, the answer is `409 table_not_available`, and its `detail` names them: compile
  one of them again. The table asks for no new approval by itself. More in the [reference](docs/reference/units/automation.md#the-table-of-a-rule-set).
- **`automation`: no route hands out a manifest any more.** `GET /automation/recipes/{r}` and `GET /automation/programs/{p}/manifest` are gone,
  and so are the field `manifest` of the descriptor's `programs[]` and the codes `program-unknown` and `manifest-unavailable`. Since
  only bundles of version 5 are loaded, the two answered `404` for every name, and the field was `null`. **Before the update** look
  whether a client of yours asks for them, or needs the field to be there. A workflow's graph and a rule set's table are there in their place.
- **`automation`: a person reviews a share of the decisions.** The `review` of a deployment, until now read and not used, says by route
  which parameter holds the share. When a run has ended, the service draws from its decisions; `GET /automation/reviews` lists them, and
  `POST /automation/reviews/{itemId}` takes one verdict for each, `confirmed` or `wrong`. Both need a role in the new `ops.reviewRoles`
  (`AUTOMATION_OPS_REVIEW_ROLES`, in the chart `automation.ops.reviewRoles`), which is empty by default. The package `automation.ops` has the
  entity `review_item` and the queries `review_open` and `review_done`: take the offered policies again, and rename an entity of your own
  that is called `review_item`. If the package is loaded already, update in the order that the
  [reference](docs/reference/units/automation.md#the-operators-lists) gives. When a deployment has a `review`:
  - **Before the update look at its parameter.** A commit is refused when the parameter is missing, is no decimal from 0 to 1 with four
    digits at most, or is there twice with different values. Until now nothing looked at it.
  - **After the update approve the deployment again, once.** The share is now a part of its fingerprint, and a request for the deployment
    is `409 not_approved` until then.
  - Runs that an older version admitted are not drawn from.

  More in the [reference](docs/reference/units/automation.md#the-review-of-decisions). **Update with all replicas stopped (`Recreate`).**
- **`automation`: a review of a route that nothing decides is refused.** When the `review` of a deployment names a route that neither its
  recipe nor a recipe of its workflow decides, no decision was ever drawn for it, and nobody was told. Such a commit is refused now with
  `422 bundle-invalid`, and the message lists the routes there are; what was served before is still served. A commit that is loaded already
  stays as it is. The compiler refuses it since `grammar/v0.23.5`, when the whole project is built.
- **`automation`: when a client asks for a person, the person's role counts.** With the header `X-Ttr-On-Behalf-Of` the pause, a run's protocol,
  `why`, a golden case, the ops artefacts, the approvals of a development service and `POST /automation/refresh` ask the role of that person, and no longer the client's. A client that
  sends the header and may not ask for a person is refused, `403 impersonation_not_allowed` or `client_unknown`. Without the header nothing
  changes. **Before the update:** a client that sends the header on these routes and relies on its own role needs
  the role for the person, or leaves the header out.
- **`automation`: an LLM's answer can be a template with its parameters, in a step and in a recipe.** A call that answers from a
  `def template_list` was refused with `501 workflow_not_supported` before. The model may answer `unknown`, and null for a parameter.
- **`automation`: the protocol says in which form an LLM was asked.** Each call in `llmCalls` has `form`, the SHA-256 of the JSON schema that
  was sent. The approval of a call does not cover it, so an update of the service or of the compiler can change it. More in the
  [reference](docs/reference/units/automation.md#what-an-llm-is-asked).
- **`automation`: the body of a request has a limit, 1 MiB.** A larger one is answered `413 request_too_large`, with the limit in
  `detail.maxRequestBytes`. The new setting is `maxRequestBytes` (`AUTOMATION_MAX_REQUEST_BYTES`), in the chart's values too.
  **An installation whose `grpc.maxMessageSizeBytes` is under 1 MiB has to set it before the update,** to no more than that size, or
  the service does not start. It is at least 65,536: an installation with a smaller message size has to raise that one first.
- **`automation`: a run that asked an LLM has a golden case,** with the answers in `responses` and without the prompts. It was
  `409 case_not_available` before.
- **`automation`: a decision keeps the rows that only an LLM was asked about,** and the golden case of its run has them. A run of 0.14.0 or
  0.15.0 did not keep them, so a case of it cannot be checked, also when a later version makes the case: make a new run and take its case.
  The rows are kept with those that the rule set read, in the run's protocol or in the staging store, and count towards
  `staging.maxOutputBytes` as they do. The prompts were in the protocol already.
- **`automation`: a workflow may loop over a set, and an expression may read a whole set.** A `for each` carries out its steps once for each
  row, one round after the other. The result has every round in `rounds`, which was always empty until now. A run with some failed
  rounds ends `partial`, and one whose loop failed in every round ends `failed`. A `let`, an `if` and a `switch` read a set as a table.
  Before, a workflow with either was not admitted. New setting: `engine.maxRounds` (`AUTOMATION_ENGINE_MAX_ROUNDS`, 1,000): a loop
  that would bring its run to more rounds fails before its first one. With a loop inside a loop a run can have more.
  More in the reference: [A loop over a set](docs/reference/units/automation.md#a-loop-over-a-set).
- **`automation`: a column of whole numbers in a verdict table can become wider.** When the entity has `bigint` where the table has
  `integer`, the refresh changes the table, and all rows stay. Before, such a commit was `422 bundle-invalid`. The table is
  written anew and is locked meanwhile, so do not restart the service before the refresh is answered; a view over the column has to be
  dropped first. A commit that does not fit the tables is refused with all that is in the way, not with the first of it. **Update
  `automation` to this version before you compile with a compiler that writes such a type.** More in the
  [reference](docs/reference/units/automation.md#the-verdict-table).
- **`automation`: two recipes of one name in a commit are refused, and a recipe that changes its package is named.** The verdicts of a recipe
  go to a table of its name, whatever its package. When a second file defined that entity, in another package or folder, the last file by
  its path was taken without a word, and the table was made from it. Now such a commit is `422 bundle-invalid`, with both packages
  and both files, and so is one with a recipe whose own bundle has no entity for its verdicts. The bundle that is served stays served.
  **Before the update** look for such a second file: the next commit is refused until one of the two has another name or is gone. When a
  recipe's entity has another package than in the served bundle, the refresh warns, for a preview as well: name the new
  package in `TRANSLATE_PLACED_PACKAGES` of `translate`. More in the [reference](docs/reference/units/automation.md#the-verdict-table).
- **`automation`: the code that opened, evaluated and closed a recipe run is gone.** The calls that reached it have answered `404` since
  0.12.0, so no call changes. Past runs read as before, by their status, batch, route rows and protocol, and the service still ends by
  itself the runs that an older version left. The load of a bundle no longer prepares the plans of such runs, and with that the log
  line `automation: obligation placement unavailable in pinned world …` is gone.
  Three settings that only such runs read are gone too: `budgets.detailLimit`, `worldZones` (`AUTOMATION_WORLD_ZONES`) and
  `engine.clientId` (`AUTOMATION_ENGINE_CLIENT_ID`, in the chart's values as well). A deployment that still sets them starts as before,
  and they have no effect. No table changes.
- **`automation`, `metadata`: models are read with `tatrman-grammar` and `ttr-metadata` 0.23.7.** Bundles that 0.23.4 compiled still load,
  but for what stands below. **Before the update look at the bindings of your model, and at the `review` of its deployments:**
  - **A target in quotes,** such as `target: { column: "db.dbo.customer.email" }`, **is found now.** A column, a view or a query in quotes
    was lost without a word. So was a table, unless it stood in a `def er2db_entity` and was written in full, `"db.dbo.customer"`. In
    canonical YAML a plain text after `column:` is one in quotes, and `ref:` is not. So a query can answer more than before. **A rule that
    closes a column has to name this one too: look at your rules first.** An operation whose query reads a binding that was lost has
    another fingerprint, and a new commit with its workflow is `422 bundle-invalid` until the workflow is compiled and approved again. A
    recipe and a shared query that read one still load, and need a new approval after their next build.
  - **A target in quotes that is no name,** such as `"db.dbo.customer.e mail"`, is an error. `metadata` does not take such a model, unless
    `METADATA_STRICT_SWAP` is `false`: a refresh keeps the one before, and after a start the service is not ready. `automation` warns
    where the binding stands in `model/`. In `automation/` or in a file with a world it refuses the commit with `422 bundle-invalid`,
    and after a start it serves nothing until a corrected commit is there. A new commit is refused too where the query of a
    workflow's operation reads the binding. **Correct it while the older version still runs.**
  - **A target with a package that is not the package of the table, view or query:** a commit with a workflow whose operation reads the
    entity is `422 bundle-invalid` until the binding is corrected. Before, the package was passed over.
  - **A parameter that two packages define, where the `review` of a deployment names it,** is an error, also with the same value in both.
    `automation` refuses the commit with `422 bundle-invalid`, and after a start it serves nothing until a corrected commit is there.
    `metadata` does not take such a model either. **Give one of the two another name while the older version still runs.**

  Where two packages of a model define a table, an entity or a query of one name, the model has one of the two, as before. `metadata`
  now warns of it and names both.
- **`automation`, `metadata`: models are read with `tatrman-grammar` and `ttr-metadata` 0.23.4.** Bundles that 0.23.3 compiled still load,
  with one exception. If a binding, a relation or a foreign key of your model names something with a package of several parts, such as
  `shop.model.db.dbo.orders`, an operation whose query reads it has another fingerprint, and a new commit with its workflow is
  `422 bundle-invalid` until the workflow is compiled and approved again. A recipe and a shared query that read it still load, and
  need a new approval after their next build.
  **Before the update look in your model for two things that are errors now:**
  - **A file that declares a package whose second or later part is the name of a schema** (`db`, `er`, `cnc`, `ws`, `obj` or `world`),
    such as `shop.db`. `metadata` does not take such a model, unless `METADATA_STRICT_SWAP` is `false`: a refresh keeps the one
    before, and after a start the service is not ready. `automation` warns, and refuses the commit with `422 bundle-invalid` where the
    package stands in `automation/` or in a file with a world. Give that part another name.
  - **A parameter of a `def template_list` that is not `int`, `decimal`, `date`, `timestamp` or `bool`.** `metadata` does not take such
    a model either, and `automation` refuses the commit.

  Repair both while the older version of `automation` still runs: at its start the new one reads the served commit again, and with one of the
  two errors it serves nothing.
- **`automation`: the model is read with compiler library 0.23.3, and workflows are compiled again for it.** The fingerprint of an operation
  covers what it names: the columns of its schemas, the text of its query, and what the entities of that query are bound to. A new
  commit whose workflows call such an operation, compiled by 0.23.2 or before, is `422 bundle-invalid`. **Before the update compile every
  workflow and every recipe of the model's repository with 0.23.3 and commit them; after it, refresh and approve them again:** they
  have new fingerprints. **What an operation names, and what its query reads, must stand in `model/` or `automation/`;** with a part of
  it in a third model root no new commit loads until that part is moved. The served bundle and the runs that began with it go on. The
  finding ends with "and approve it again", and one for a name that leads to nothing says which folders the service reads. More in the
  [reference](docs/reference/units/automation.md#the-pieces-a-manifest-uses).
- **`automation`: a `decide` fails when its answer does not fit its candidates.** A row without a key or about no candidate, more than one row for
  a candidate, and a candidate without any row are no verdicts: the step fails, and the message and the protocol (`misfits`) have the
  numbers. In a table with `mode: all` a candidate may have several rows. What the compiler writes today is decided as before.
- **`query` chart: a network policy for the gRPC and Flight SQL ports, off by default.** With `networkPolicy.enabled`,
  only the pods of `networkPolicy.grpcFrom` reach the gRPC port, and only those of `networkPolicy.flightFrom` the Flight
  SQL port (`[]` for nobody). The chart does not render with an empty `grpcFrom`, or with a port `flight` in
  `ports.extra` and no `flightFrom`. The HTTP port stays open. The policy takes effect where the cluster enforces
  network policies. In the `dispatch` and `worker-postgres` charts, whose policies share the template, a port of
  `ports.extra` now needs its own list the same way; without such a port nothing changes.
- **`worker-mssql`, `worker-polars` charts: the same network policy as `worker-postgres`, off by default.** With
  `networkPolicy.enabled`, only the pods of `networkPolicy.grpcFrom` (`dispatch`) reach the gRPC port; the HTTP port
  stays open. Where `charon` uses the Polars worker, it needs an entry of its own.
- **`automation`: the ops policies cover the service's own tables beside its entities.** They refuse a
  caller without an ops role instead of answering with no rows, and they no longer rule the entity `approvals`.
- **`automation`: a recipe can decide over the set of another step.** A workflow whose `decide` gives its recipe a set, such as the rows
  that a `call` has read, is no longer refused with `501`. The set is read from the staging, at most `query.maxLimit` rows of it, and the
  protocol names the step it came from, in `given`. A commit in which the set does not have the columns that the recipe declares is not
  loaded. Such a recipe can still not be asked for by itself, and one that asks an LLM about the rows of a given set is refused.
- **`automation`, `lex-matcher`: the log line for a broken database connection names its SQLState.**
- **`automation`: the chart sets the heap's share, and a larger memory limit.** The limit is 1536Mi instead of 1Gi, the heap gets 40
  percent of it (`jvm.maxRamPercentage`), the C library uses two arenas (`jvm.mallocArenas`), and the request is 448Mi instead of 384Mi.
  Before, the heap was a quarter of the limit, by Java's own default. **An estate that sets its own memory limit for `automation` keeps
  it, and the heap gets 40 percent of that one:** take the new limit too, or measure values of your own and set the
  share with the limit. An own request stays as well; 448Mi is a little more than the service holds at
  rest. A share that an estate gives in `JAVA_TOOL_OPTIONS` no longer counts, because the chart's own comes later; an `-Xmx` there still does.
  More in the reference: [The size of a message](docs/reference/units/automation.md#the-size-of-a-message).
- **`query`, `translate`, `validate`, `dispatch`, `worker-postgres`: the charts set the heap's share.** The heap gets 50 percent of the memory
  limit in `query` and `worker-postgres` and 40 percent in the other three (`jvm.maxRamPercentage`), and the C library uses two arenas
  (`jvm.mallocArenas`). Before, the heap was a quarter of the limit, and steps with about 10,000 wide rows ran out of memory in `query`.
  Limit (1Gi) and request (512Mi) stay. **An estate that sets its own memory limit for one of them keeps it, and the heap gets the new
  share of that one:** below 1Gi set a share of your own, because what is outside the heap does not shrink with the limit. The pods hold
  more than before under large steps and after them. Many large steps at once can now end the pod of `query`, `dispatch` or
  `worker-postgres`, and not only the one call, because the heap and the buffers outside it can together reach the limit. **Keep to four
  large reads at once;** a later release changes the shares.
  A share that an estate gives in `JAVA_TOOL_OPTIONS` no longer counts, because the chart's own comes later; an `-Xmx` there still does.
  More in the reference: [The size of a message](docs/reference/units/automation.md#the-size-of-a-message).
- **Charts of the services: `jvm.maxRamPercentage` and `jvm.mallocArenas`.** Any service on the JVM can be given the heap's share of its
  pod's memory limit, and the number of the C library's arenas. A chart that sets neither renders as before, and an own
  `JDK_JAVA_OPTIONS` or `MALLOC_ARENA_MAX` in `extraEnv` stands alone.
- **`automation`: one large decision at a time.** Two decisions over the largest parts did not fit in the memory of a pod together. Now
  each replica makes one large `decide` at a time, and the others wait their turn without taking a thread. Large is one whose parts held
  more than `decide.smallBytes` (2 MiB) together in the heap once, or that this process has not made yet with the rows of the same
  principal. More in the reference: [Large decisions](docs/reference/units/automation.md#large-decisions).
- **`automation`: a decision that holds too much fails with its own words**, before the memory is full: above `decide.maxHeldShare` (55)
  percent of the largest heap. The message names the recipe, what it held and the most. The protocol keeps the rows of a decision
  for a key up to 500,000 values, beside the limit in bytes.
- **`automation`: a question "why not" is answered one at a time in each replica.** Meanwhile another one gets `503 why_busy` with `Retry-After`.
- **`automation`: a lack of memory in the service itself has the code `out-of-memory`** where a call's answer was lost to it. It read
  as a failure of `query` before.
- **`automation`: reads have a connection to `query` of their own.** On the one connection that all calls shared, a large read that ran
  out of memory could take a procedure call under way with it, whose answer was then lost.
- **`automation`: a commit loads when its manifests fit its model.** Every piece that a manifest names stands in its `uses` with one
  fingerprint. The fingerprints of operations, LLM calls, closed and template lists, and of a piece's `values`, are the ones the
  service computes from the model of the commit, and a used recipe or workflow has the one of its own manifest. A difference is
  `422 bundle-invalid`, and the served bundle stays. **Commit a change of the model together with the pieces that were compiled again
  for it**; the finding names them, the compiler's version and the service's. Bundles that are stored are not compared again.
  More in the [reference](docs/reference/units/automation.md#the-pieces-a-manifest-uses).
- **`translate`, `validate`: the names in a plan are the model's.** `translate` writes the model's own name of a table into
  a plan. `validate` compares its rules with that name, and refuses a relation that it cannot place in the model when a rule
  is loaded. Where it cannot be decided whether a rule covers a relation, a caller under that rule is refused with
  `relation_undecided`. More in the [reference](docs/reference/units/validate.md#the-names-in-a-rule).
- **`llm-gateway` chart: a seeded key can have limits of its own.** An entry of `keySeed.teams` takes `budgetUsd` (US
  dollars a month) and `rpmLimit` (requests a minute). The gateway takes the smaller of the team's number and the key's.
  A value that is not a number above 0 is refused. An entry without the two fields leaves its key's row as it is. The
  seed's log shows both numbers of each row. An entry with any other field than `team`, `vaultKey`, `budgetUsd` and
  `rpmLimit` is now refused (before, it was ignored), so a misspelled limit is not taken for none.
- **`llm-gateway`: a team `automation`, for the LLM calls of the `automation` service.** A key can be issued for it. Its
  cost centre begins with `automation/`. It has a budget of 100 USD a month, which is hard: once it is used up, a call is
  answered `429` with `x-gateway-reason: budget_exceeded`. Its limit is 300 requests a minute. Both numbers are the most
  a key of this team can have; a key may set less, and a key without a budget of its own
  has the team's. No key comes with it.
- **`worker-postgres`, `worker-mssql`: the warning for a failed statement names the run and the error.** It has the connection id,
  the number of parameters, the statement's length, the correlation id, the error's class and the database's code (SQLSTATE, for
  SQL Server its error number too). The statement, the database's message and the exception are at DEBUG, where they can hold
  values. Both lines have the correlation id. A failed row write of `worker-postgres` has the same two lines. The caller gets
  the message and the receipt as before. More in the reference:
  [worker-postgres](docs/reference/units/worker-postgres.md), [worker-mssql](docs/reference/units/worker-mssql.md).
- **`worker-postgres`: one statement per question, always in a read-only transaction.** This holds on every connection; before, a
  connection with `read-only = true` ran its questions without a transaction. A question with more than one statement is
  answered with `more_than_one_statement`, and none of them runs. What a question sets for its session does not stay for the
  next one. A question costs one more round trip to the database, its rollback. Row writes and stored procedures are as before.
  **Before you update, look at the connections that have a `jdbc-url` of their own,** also at one that comes from a secret. With
  `readOnlyMode=ignore` or `preferQueryMode=simple` in it the worker answers every question on that connection with
  `connection_not_for_questions`, and the message names the setting. Take the setting out. Look also for functions that write
  to a table, and for `nextval`, called by a question itself or through a view: PostgreSQL now refuses them on a connection with
  `read-only = true` too, where they could succeed before. More in the [reference](docs/reference/units/worker-postgres.md).
- **`worker-postgres`, `worker-mssql`: for a statement over 65,536 characters, which a receipt leaves out, the log at DEBUG has its length
  and the correlation id.**
- **`query`: the warning for a receipt that could not be written has the correlation id, the error's class and the SQLSTATE.** The
  error's message and the exception are at DEBUG, where they can hold values.
- **`worker-postgres`, `worker-mssql`, `query`: the connection pool's logger is at ERROR.**
- **`logging-config`: the call log masks the `sql_preview` of a grounding result**, unless `GRPC_LOG_SHOW_VALUES=true`.
- **`automation`, `metadata`: whose token it is.** A token is a client's own when it carries the client's id (`client_id` or
  `clientId`) and the user name of that client's service account. Every other token is a person's, by the user name. Refused with
  401 are a user name of the service account's form without the matching client id, a token without a user name, and one with
  two client ids that differ. **The token of each client must carry its `client_id` and its user name.** In `automation`
  a caller is the author of a deployment when name and kind are the same: both a person, or both a service.
- **`query`, `dispatch` and `automation`: an answer between the services may have 32 MiB, no longer 4.** Their clients refused every answer
  over 4 MiB, although the servers take 32: a read with wide rows failed, and a large write of verdicts too, after it had been
  committed. The clients now take what the service's own `grpc.max-message-size-bytes` says. `automation` has that setting too
  (`AUTOMATION_GRPC_MAX_MESSAGE_SIZE_BYTES`, in the chart `grpc.maxMessageSizeBytes`). **Update the three together**, and look at their
  memory: each holds a whole answer while it is under way. More in the
  [reference](docs/reference/units/automation.md#the-size-of-a-message).
- **`automation`: what is too large says so, and is not tried again.** A step whose request or answer is over the limit between
  `automation`, `query`, `dispatch` and the worker fails at once, and the message names the size; until now a write of verdicts was
  sent again until the step's time was over. A `decide` whose verdicts need more than half of a message to be replaced fails before
  anything is sent. `POST /automation/query` has the new code `message-too-large`.
- **`automation`: a step in which the memory runs out fails, and is entered once.** The message is `the service ran out of memory while
  it performed the step`; until now the step was entered again until the run's deadline. A write that was sent and not answered is
  `done_not_confirmed`.
- **`automation`: `/health` answers `503` when the workflow engine can take up no job any more.** It used to answer `200` whenever the
  process did. With the chart's probe Kubernetes then restarts the service. The service's periodic work goes on after any error.
  More in the [reference](docs/reference/units/automation.md#when-memory-runs-out).
- **`query`: a message that is too large for `translate` or `validate` is told as that.** The codes stay `detector_unavailable`,
  `translator_unavailable` and `validator_unavailable`; the message is the gRPC library's own, with the limit and the size, where
  `Compile` and row writes used to give a sentence without the cause. `automation` ends the step at once;
  only the call of a procedure is sent again, as often as its `retry` says.
- **`query`: the new code `query_unavailable` when query itself runs out of memory** before anything has gone on to `dispatch`: nothing
  has run, and `automation` sends the step again. It used to be told as a failure of `translate` or `validate`, or as `query_failed`.
- **`logging-config`: the call log masks the values of parameters and literals.** `GRPC_LOG_SHOW_VALUES=true` shows them. Masked
  with them are a `source` that is not SQL, what the translator wrote (its `output`, a receipt's `statement`, a stage of
  `Explain`), a bytes field and a field the service does not know. The rendering of a request or an answer stops at the cut, and
  the end of the line gives the message's size in bytes. What is masked and what is not is in the [reference](docs/reference/libraries.md#the-call-log).
- **`LOG_LEVEL` defaults to INFO** in `automation`, `chrono`, `dispatch`, `geo`, `grounding-mcp`, `money`, `query`, `translate`,
  `validate`, `worker-mssql` and `worker-postgres`. It is the level of a service's own log, of its call log and of the libraries in it that
  have no level of their own. A word that is no level counts as INFO, in `resolver` too.
- **`automation`: the verdicts of a workflow go to the model's verdict table.** With `verdicts.sink: door`, the default, a workflow with a
  `decide` is no longer answered `501`: its verdicts are written through `query`, as the run's identity, to the table of
  `<recipe>_verdict`, which the service creates. It needs a read and a write route for that storage
  (`AUTOMATION_DOOR_ROUTES`, `AUTOMATION_DOOR_WRITE_ROUTES`), the run's identity in `QUERY_ROW_WRITES_PRINCIPALS`, the entity's package
  (`automation.generated`, or `<the recipe's package>.generated`) in `TRANSLATE_PLACED_PACKAGES`, and recipes built with compiler 0.23.2 or later. **A table of that
  name from an earlier version has another key, and a commit is refused while it is there, with either sink**: drop or rename it before
  the update. With `verdicts.sink: direct` the verdicts go to the service's ledger as before. More in the
  [reference](docs/reference/units/automation.md#the-verdict-table).
- **`automation`: a write without a workflow.** `POST /automation/operations/{operation}/call` performs one operation of the model, and
  `POST /automation/raw/procedure` a procedure that no model names. They need the client roles `guarded-write` and `raw-write` of the
  client that `auth.audience` names; without `auth.audience` every such call is `403`. The answer has what became of the write and what the
  procedure put out. Only the caller that made such a call reads and cancels its run. **The raw route is on by default**: set
  `AUTOMATION_RAW_ENABLED=false` (in the chart `raw.enabled`) to take it away. More in the
  [reference](docs/reference/units/automation.md#a-direct-call). **Update with all replicas stopped (`Recreate`)**: the migration V28 adds two
  kinds of runs, which a replica of an older version cannot perform and would end as abandoned.
- **`automation`: a workflow or a recipe can be tried on one's own preview.** `POST /automation/requests` takes the `slot` of a preview,
  with `dryRun: true` and the person's token. The preview's pieces decide, without an approval for what it changed; who may ask, and
  as whom the run reads, stay what the served bundle says. The result names the `slot` and the `bundleId`. New refusals:
  `404 slot_unknown`, `409 preview_moved`, `422 trial_invalid`. `"slot": "main"`, until now refused, is what is served. More in the
  [reference](docs/reference/units/automation.md#a-trial-on-a-preview). **Update with all replicas stopped (`Recreate`)**: the migration
  V29 adds columns to the runs that every step reads; a replica of an older version does not read them and must not perform a step
  of a trial. **Before going back to an older version**, let the runs that are under way end, and withdraw the stored trials, as the
  [reference](docs/reference/units/automation.md#going-back-to-a-version-without-trials) says: an older version does not know trials.
- **`automation`: a dry run can be read as a golden case.** `GET /automation/requests/{runId}/case` answers a dry run of a workflow or a
  recipe, a trial included, with the request, when the run was, the rows that each step was given, and the result. A skipped write has
  `"outcome": null`. It is for who may ask "why not", and not for the client that made the request. For a run without a case it is the new
  code `409 case_not_available`. A replica makes one case or answers one "why not" at a time, else `503 why_busy`; over more than 1 MiB
  of kept rows either also needs the place of a large decision. More in the
  [reference](docs/reference/units/automation.md#a-run-as-a-golden-case).
- **`automation`: a decision about every candidate keeps the rows it was made from**, in the staging store and up to
  `staging.maxOutputBytes`, so that `…/why` answers for each of its candidates; until now that was `409 inputs_not_kept`, as it still is
  for the runs of an older version. The store needs room for them. When it does not take them, the decision stands without them.
- **`automation`: the staged rows of a workflow's run stand longer.** Those of a dry run stay for `retention.stagingHours` after its start
  also when it ended well, where it was `retention.graceHours` after its end. Those of a run that has not ended stay until
  `retention.stagingHours` after its deadline: until now a run that took longer than that lost them under way. More in the
  [reference](docs/reference/units/automation.md#how-long-staged-rows-are-kept).
- **`automation`: a workflow can run another one, and a step can read one value of a set.** Both were answered `501` before the
  run until now. The called workflow has as its request what the `do` gives it, and its `return` is what the `do` gives. A
  failure inside is told with its path, `answer/ttr_fail_1`. A step that reads one column of a set gets null for no row and the
  value for one row, and fails for more. A set as a whole is still not read. More in the
  [reference](docs/reference/units/automation.md#a-workflow-that-runs-another). **Update with all replicas stopped (`Recreate`)**: a
  replica of an older version cannot perform such a workflow and would fail its run. Before going back to an older version, let these
  runs end.
- **`automation`: a dry run passes over a user its deployment does not take.** Under a named identity without `user: gates_writes` it was
  `422 user_not_accepted`; it still is when the run is not dry.
- **`automation`: the descriptor's `workflows` have each deployment's own properties**: `runAs`, `user`, `deadline`, `enabled`,
  `dryRun` and `review`. The preview authority is asked about all previews of a caller at once, for up to 7 seconds; when it gave no
  answer about one, the list is without it and the descriptor has `"previewsIncomplete": true`.
- **`automation`: the protocol has what a confirmed write put out.** The step's entry of a procedure call has `returned`, the outputs the
  procedure gave, for every code; until now it was left out for a code that is a success. This holds for a workflow's run too. A
  workflow's result does not change: what its `return` names.
- **`automation`: the loader takes one file per process key and refuses a second file under a key it already holds**, with
  `422 bundle-invalid`. A process file is held whatever its name is. A workflow's key of a reserved form is refused.
  More in the [reference](docs/reference/units/automation.md#the-forms-of-a-process-file).
- **`automation`: the loader checks a workflow's file against the forms the compiler writes, and its key against its content.** A
  commit with a workflow whose process file was written or changed by hand is refused with `422 bundle-invalid`. The forms are in the
  [reference](docs/reference/units/automation.md#the-forms-of-a-process-file).
- **`automation`: a decision by a key no longer ends for want of memory because of rows that its record does not keep.** The rows it was
  given are counted first, and only what is kept is written out. What a record keeps and says is as before. Asked why a candidate has its
  route (`…/why`), the service no longer writes the kept rows out a second time.
- **`worker-postgres`: a row write with parameters no longer costs the square of its rows.** Every row is translated by a call of
  its own, and each call carried the parameters of all rows. It now carries only those that the row names. The
  statements, the bound values, the transaction, the answer and the receipt are as before. Two measures of 3,000 rows with seven
  parameters each, one run each: a unit probe with a fake database sent 3.0 GB to the translator before and 1.5 MB now; the real
  worker, called directly, with the real translate service and PostgreSQL 16 took 174 s before and 4 s now.
- **`query`, `validate`: a plan that writes rows which stand in the plan itself stays out of receipts and of the LLM guard**: a
  row write, a procedure call's arguments, a store over literal rows. `ExecutionReceipt.plan_omitted_reason` has a new value for
  it, `values_in_plan`, beside `over_cap`. With the LLM guard on, `validate` does not send such a plan to the model and passes
  it with the warning `llm_guard_not_applicable`; until now it was reviewed as a read is. A store whose rows come from a read is
  kept and reviewed as before.
- **`automation`: a preview's refresh can have roles of its own, and a service can refresh a preview for the person who made
  the change.** The new `previews.refreshRoles` (`AUTOMATION_PREVIEWS_REFRESH_ROLES`, in the chart
  `automation.previews.refreshRoles`) says who may call `POST /automation/refresh?branch=…`; `auth.refreshRoles` then gates the served
  bundle alone. Unset, the roles of `auth.refreshRoles` refresh both, as before. With a service's token, until now always
  `403 refresh-forbidden`, the preview authority is asked whose the change is, and the preview is that person's; the service
  cannot read it. It needs a preview authority that answers a question without a `person`. A field of its answer that the
  service does not know no longer fails the refresh. **The person whose preview it is now sees and uses it without a refresh
  role**; until now that asked one too. More in the [reference](docs/reference/units/automation.md#who-refreshes-what).
- **`automation`: a recipe can ask an LLM what a text means.** A recipe with an LLM call was refused; it is now performed, through an
  OpenAI-compatible gateway. The answer is one of the items the call lists, and the rule set decides over them. **Set
  `AUTOMATION_LLM_GATEWAY_URL`, `AUTOMATION_LLM_GATEWAY_KEY` and `AUTOMATION_LLM_COST_CENTER`** (in the chart `llm.*`, the key by a
  secret); without them such a recipe is still refused. Every LLM call needs an approval of its own, with the new kind `llm_call`.
  A trial on a preview asks a changed prompt without one, but only at a model that an approved call of the served bundle asks;
  otherwise it is `409 not_approved`.
  The result's `decisions` have the `remarks`, each text with what it was taken for, and the protocol has every prompt and
  answer. New codes of a failed step are `llm-unavailable`, `llm-busy`, `llm-refused` and `llm-answer-unfit`. More in the
  [reference](docs/reference/units/automation.md#what-an-llm-is-asked).
- **`automation`: blanks at the end of a text do not count** in a decision, in "why not" and in a workflow's `let`, `if` and `switch`,
  wherever the text comes from. A column of a fixed width (`char(n)`) has them. What goes to a source or into a write goes as it was
  given. The key of a verdict has no such blanks. A row whose key is nobody's is counted at its read in the protocol, or fails the
  step when the database was asked for one candidate. A rule or an expression that compares a text with a constant written with such
  blanks fails the step and says so. More in the [reference](docs/reference/units/automation.md#decisions).
- **`automation`: a workflow can write, by a stored procedure.** A `call` of an operation of the kind `procedure` is no longer answered
  `501` when it writes. It goes through `query`, where the policy decides; the result's `effects` say what became of it. **Set
  `AUTOMATION_DOOR_PROCEDURE_ROUTES`** (in the chart `door.procedureRoutes`) for each database that is written to: without an entry
  the call is not made (`connection-unmapped`). A deployment with `user: gates_writes` asks the policy for the run's user before each
  write; a run without a user is not gated. More in the [reference](docs/reference/units/automation.md#a-write).
- **`automation`: update it with the strategy `Recreate`.** The migration V27 adds an empty column to the runs, for the
  groups of a run's user. A replica of the older version would admit runs without them, and answers `501` to a workflow that writes.
- **`automation`: the sentence of `deadline-exceeded` and `DEADLINE_EXCEEDED` is now "no answer came in time"**, for a step of a
  workflow and for `POST /automation/query` alike.
- **`automation`: a recipe can be asked for by itself.** `POST /automation/requests` takes `recipe` in place of `workflow`, for a
  recipe with a deployment of its own and a grant on `recipe:`. The key has all of the recipe's key columns, or is empty for
  every candidate. The result has `recipe` in place of `workflow` and no `returned`. More in the
  [reference](docs/reference/units/automation.md#a-single-recipe). **Update with all replicas stopped (`Recreate`)**: a replica of
  an older version cannot perform such a run.
- **`automation`: why a candidate got its route, and no other.** `GET /automation/runs/{runId}/steps/{path}/why?key=…` answers for a
  decision with a key, for a caller with a role in `ops.roles`, as long as the run's protocol can be read. More in the
  [reference](docs/reference/units/automation.md#why-not).
- **`automation`: a run's protocol is read with an operator's role. Breaking for who reads their own.**
  `GET /automation/runs/{id}/protocol` now asks for a role in `ops.roles`. A caller with it reads the protocol of a run also when
  somebody else opened it. Without it nobody does, not even who opened the run: the answer is the same `403 identity` as for a
  run that does not exist. The protocol holds what was read under the deployment's identity, which its caller may not have
  been allowed to see. `ops.roles` is empty by default, and then nobody reads a protocol by the route. **Set it before the
  update** to the operator role of the installation's own realm, in the chart's `configFragment.content`:
  `automation.ops.roles = ["<operator role>"]`. It needs `automation.auth.audience`, or the service does not start. The same
  roles also open the ops package and the policies (`/automation/ops/…`). The status, the batch, the route rows and the
  result of a run are read as before.
- **`automation`: a failed `POST /automation/query` answers in the service's own words.** The `message` of an error of the read is now
  its code and a sentence, as `parse_failed: the statement could not be read as SQL`; until now it was the text of
  the query service or the database, which can name a host or a schema. The status, the error's `code` and `detail.code` are as
  before, except that a `detail.code` that is no plain word becomes `step-broken`. **The author of a statement no longer reads which
  name is wrong**: that is in the service's log, on a line with the run's id. For a `statement` the answer still says
  in which line, as the number `detail.line`, when it is known. A request without a storage is no longer told which
  storages a world has. More in the [reference](docs/reference/units/automation.md#what-a-failed-query-says).
- **`automation`: an operator reads the protocol of a workflow run.** `GET /automation/runs/{id}/protocol` answers it with the
  schema `protocol/v2` and the sections `request`, `admission`, `cancel`, `pins`, `step`, `result` and `addendum`, for a caller
  with a role in `ops.roles` and nobody else. The entries are answered as they are stored, also texts from databases and
  services. Each entry now has the time it was written at; before, a late answer could stand before the run's end. Other
  runs are answered with `protocol/v1` as before. More in the
  [reference](docs/reference/units/automation.md#the-protocol-of-a-workflow-run).
- **`automation`: the descriptor names what must be approved before a workflow can run.** `GET /automation/` has a new array
  `workflows`: one entry per deployment of a workflow or of a single recipe, with every approval a request for it is checked
  for. The other arrays are unchanged. `scripts/approve-all.sh` approves from it too; it now ends with 1, in a dry run as
  well, when a piece is not served as its user names it. More in the
  [reference](docs/reference/units/automation.md#what-must-be-approved).
- **`charon`: the image gives back more of the memory that large moves have used.** It now also sets
  `MALLOC_MMAP_THRESHOLD_=131072`. In two runs of ten minutes on amd64 that differ in nothing else, with reads of large
  tables beside other large moves, the container came to its limit of 1 GiB without the line and to 747 MiB with it. That is
  no upper bound: single runs under other conditions went higher. It does not change what is refused. A deployment that sets
  this variable itself should drop it.
- **`charon`: large tables no longer take the memory from each other.** A table read that turns out to be large takes
  room for all it may still need. If other moves hold that room, it gives back its rows and its connection, waits, and
  **reads the table once more from the start**; the target gets what the second read saw. Small tables and tables that go
  into another table are read at once, as before. The connection goes back to its pool after the last row. More in the
  [reference](docs/reference/units/charon.md).
- **`charon`: large moves that come at once now wait for each other** instead of being refused, so more of them work and a
  single one takes longer: with several at a time it can take several times as long. **A caller's deadline has to allow for
  the wait**: up to `charon.move.wait-ms` (30 seconds), twice that for a large table that is read again, and with Redis up to
  20 seconds more. At the default limits large moves pass practically one at a time. **With more of them at once than can pass
  in that time, or on a slow machine, a move is refused with `memory_exhausted` after the wait**, and nothing is written: send
  it again, or raise `charon.move.wait-ms`.
- **`charon`: tables of wide rows or of many columns are read in smaller batches**, of at most 16 MiB. A target can so get
  more and smaller batches than `chunk_rows` asks for. One fetch from PostgreSQL is limited to 64 MiB. **Rows wider than that
  together are now refused with `memory_exhausted`**; `maxResultBuffer` in a connection's `jdbc_url` changes the limit.
- **`charon`: a stored value takes little more memory than its size when it is read.** One with a few numbers a row took
  twice its size and was refused from about 93 MiB on.
- **`charon`: a move into Redis for which memory runs out answers `memory_exhausted`** when the value was not sent, and no
  longer `commit_outcome_unknown`.
- **`charon`: when Redis has let a command wait for its whole time limit, later moves with Redis are refused after about a
  second** with `endpoint_unavailable`, until it answers again. Before, each waited for the whole limit.
- **`automation`, `metadata`, `resolver`: models are read with `tatrman-grammar` and `ttr-metadata` 0.23.1.** A model may now
  have a deployment of a recipe (`recipe:`), a grant whose `as` is `caller` or `on_behalf_of`, and a `golem` operation without
  `response`; an older `automation` refuses a commit with any of them. **Update the services before such a model.** A workflow
  that asks an agent is still answered `501 workflow_not_supported`.
- **`automation`: a grant opens every way a deployment runs.** A deployment that runs as its `caller` or `on_behalf_of` a user
  answered `403 no_grant` to everybody. It can now be asked for by whom a grant with the same `as` names; nothing runs without
  a grant.
- **`automation`: a computed float is read unchanged by the steps after it.** One with 16 or 17 digits could change in its last
  digit, and a very small or very large one failed the step that read it. This holds for bundles of compiler 0.23.1 and
  later; one of 0.23.0 does not say which number is a float and is read as before. Decimals stay exact.
- **`automation`: a workflow with a value whose declaration cannot be read is not run.** An unknown type, or digits that no
  decimal can have, such as 40 after the point, loaded without a word, and the run failed, at the worst after its writes.
  Now the load names the field in its warnings, and a request for the workflow, or for one that runs it, is answered
  `501 workflow_not_supported` with the field in `detail`.
- **`automation`: a workflow of `let`, `if`, `switch`, `return` and `fail` runs.** It is admitted when all of its steps are
  of these kinds and read single values. The result has the mapped values in `returned`, or the `fail`'s message. A decimal
  is rounded by the type the text gives it. More in the
  [reference](docs/reference/units/automation.md#values-between-steps).
- **`automation`: a request's decimal is held to the digits its workflow declares.** A manifest can now have a `precision` and
  a `scale` at a decimal of the request or the result. **With them, a request whose value has more digits is refused with
  `422 key_invalid`; until now such a value was rounded in the run, failed its step when it was too large, or was passed on as
  it came.** Zeros at the end do not count. This begins when the model is built with a compiler that writes the two keys; a
  decimal its text gives no numbers is then `(19,2)`. The digits of a result are not checked.
  **Update this service before the model is built with that compiler**: an older one refuses every request that gives such a
  decimal, whatever its value.
- **`automation`: a key it does not know in a declared request or result no longer stops the workflow.** It is passed over and
  named in the warnings of the load.
- **`automation`: a workflow can call an operation of the kind `query`.** The query runs with the step's values bound, as the
  identity the run was admitted with. Its rows are staged as one set; no later step can read a set yet. A call that got no
  answer is sent again, up to `retry` times or the new `calls.defaultRetry` (3), inside the step's time-out. More in the
  [reference](docs/reference/units/automation.md#calls). **Update with all replicas stopped (`Recreate`)**, or send no such
  request until the last old replica is gone: one that takes the step of such a run fails the run.
- **`automation`: a workflow can decide.** A `decide` performs a recipe of the commit that has a rule set, for one candidate
  or for all of them. The result has the `decisions` and the `refused` candidates, with a new status `partial` for a run that has
  some refused. **It needs the new `verdicts.sink: direct`** (chart: `automation.verdicts.sink`); with the default, `door`, such
  a workflow is refused with `501` as before. The verdicts are kept in the service's database. More in the
  [reference](docs/reference/units/automation.md#decisions). The update brings the migration `V26`, which changes a table of
  the journal: **update with `Recreate`**, so that no older replica runs. With `RollingUpdate` the migration and a step in
  flight can wait for each other, and a write whose end was lost by it can read `done_not_confirmed` although it was done.
- **`automation`: a commit with a wrong recipe bundle is refused at the refresh**: a statement that is missing or does not
  match its checksum, a manifest without its islands or its decision. Until now the statements of a recipe were not looked at.
- **`automation`: a run keeps what it was performed from**, in the new section `pins` of its protocol: the bundle, the release
  of the service, and every piece with who approved it.
- **`automation`: a number with more than 38 digits is refused by its name** wherever a statement is given one. Until now a
  parameter with more digits was silently taken for null.
- **`automation`: the codes `identity-unavailable` and `identity-refused`** say that a query was not asked: the identity provider
  could not be reached (HTTP 429 and every 5xx too), or it gave no token. Until now `POST /automation/query` said
  `invalid-result` for both. The time of a query now covers the fetch of the token.
- **`keycloak-auth`: without `strictEndpoint` too, the client now throws the HTTP status of an error answer**, as
  `KeycloakTokenProvider.TokenEndpointStatusException`, a new public type. Until now the body was read as a token: for a real
  error that failed too, with an exception about its JSON; an error that carried `access_token` and `expires_in` was taken
  for a token, and `CachingTokenProvider` kept it. No signature changes.
- **`automation`: a request can ask for a dry run with `dryRun: true`.** Reads are made and every write is `skipped`. A
  deployment with `dry_run` stays dry whatever the request says. Until now the field was refused with `400`.
- **`automation`: a commit with a call that is answered later (`mode: async`) is refused at the refresh**, and so is one with a
  `retry` that is neither `none` nor a number above zero. Until now it was loaded, and its requests were answered `501`.
- **`automation`: a write's answer that comes after its run was sealed is kept** in the run's protocol, in the new section
  `addendum`. The update brings one migration, `V22`.
- **`automation`: outputs kept in a staging store have an expiry and a largest size.** What is written to `redis` goes by
  itself after `staging.expiryHours` (72). **With `redis` the service does not start when `retention.stagingHours` is as long or
  longer**: where you set that to 72 or more, set the new value higher with the update. An output over
  `staging.maxOutputBytes` (16 MiB) fails its step. The chart has both as `automation.staging.expiryHours` and
  `automation.staging.maxOutputBytes`.
- **`automation`: an operator can pause the service while it runs**, for every replica at once, with `PUT /automation/pause`; `GET`
  says who paused it, when and why. Both need a role in the new `ops.pauseRoles` (`AUTOMATION_OPS_PAUSE_ROLES`, in the chart
  `automation.ops.pauseRoles`), which is empty by default: then nobody may. It needs `auth.audience`. More in the
  [reference](docs/reference/units/automation.md#the-pause).
- **`automation`: a paused service refuses `POST /automation/requests` too, and holds the writes of running workflows.** A run that reaches
  a write ends `failed` with the new kind `paused`. Until now `AUTOMATION_PAUSED` refused queries only. `503 paused` now has
  `Retry-After: 30` and is answered before the token is checked.
- **`automation`: a run that its deadline ends between two sends of a write says what became of them**: no effect when none of them
  left, `why: no_answer` when an answer was lost. The update brings one migration, `V23`, which changes `automation.effects`. **Update
  with no older replica running (`Recreate`).** Under `RollingUpdate` the migration can wait behind a workflow step in flight on an
  older replica, and a write that was done can then read `done_not_confirmed`; an older replica also does not know the pause and holds
  no write. **Stay on `Recreate` for later updates too**, until the changelog says that a rolling update is supported.
- **`automation`: a client can cancel its workflow run and read it by its own request id.** `POST
  /automation/requests/{runId}/cancel` or `POST /automation/requests/cancel?requestId=<id>`: once it is answered no write of the run
  starts, and the run ends `failed` with the new kind `cancelled`. A write already sent is not recalled; the result says what became
  of it. `GET /automation/requests?requestId=<id>` answers as the read by run id. More in the
  [reference](docs/reference/units/automation.md#the-cancel). An older replica does not know the cancel and goes on writing.
- **`automation`: the protocol of a workflow run says who was admitted**, by which grant and under which settings, in the new section
  `admission`. The update brings one migration, `V24`.
- **`automation`: `failure.message` of a workflow run no longer has the text of a door, a database or a store**, which could name a host
  or a schema. It is a code and the service's own sentence, as `UNAVAILABLE: the query service could not be reached`; the
  [reference](docs/reference/units/automation.md#workflow-runs) has the table. So is the `reason` of a write that the policy refused, or whose
  database error the operation reads as a refusal, also where the workflow reads it. A message about a deadline names the
  step and the code. **A client that reads these texts must change.** The message of a `fail`, a declared reason and what the
  service says of the request or the workflow stay whole; the text from outside is in the run's protocol. A run past its deadline
  now ends with the kind `deadline` when one of its steps failed, unless it was cancelled. The update brings one migration, `V25`, which changes
  `automation.effects`: **stay on `Recreate`**.
- **`automation`: a redirect of the token endpoint is `identity-unavailable`**, and the read is sent again. The redirect is still never
  followed. Until now it was `identity-refused`, which is final; that is now a 4xx other than 429 only.
- **`automation`: after a restart, a write whose sends are all known not to have left is no longer reported as
  `done_not_confirmed`.** It is sent again while `retry` allows it; when no send is left, its step fails and there is no effect.
- **`automation`: `why` of a write that is not confirmed is always that of its first loss.** It was `no_answer` where a restart had cut
  the first send and a later one lost its answer (now `restart`), and where an error before a send was taken for a lost answer
  (now `deadline`, when the deadline ended the run with that send in flight).
- **`resolver`: `/ready` waits for the lexicon archive.** With an archive configured it answers 503 with the reason until the
  first archive has loaded once. Before, it always answered 200, also with an empty vocabulary. The service tries again by
  itself, a mounted archive too. **A pod whose archive does not exist now stays unready.** Without an archive configured, and
  after the first load, nothing changes. `/status` has a new field `lexicon`: the archives served, skipped and failing.
- **`lex-matcher`: a new route `GET /status`, and `/ready` no longer opens with nothing to serve.** `/status` names what the
  member vocabularies and each lexicon archive loaded, what is missing, since when and why. With an archive configured and
  neither an archive nor the member vocabularies ever loaded, `/ready` answers 503 until one of them loads; the service tries
  again by itself. One loaded layer is enough, and with a refresh interval of 0 nothing changes. An archive that is absent at
  the start is now said once in the log.
- **`metadata`: `/ready` waits for the candidate store, if it is switched on.** It answers 503 with the reason until the store
  has answered once since the start; an empty store counts. The service asks again by itself. **A restart while the store's
  database is down now leaves no model until the database is back**, and a `resolver` that reads its archives from
  `metadata` waits with it. After the first answer, and with the store off, nothing changes.
- **`metadata`: `/status` has a new field `candidate_store`:** off, never asked, ready or unavailable, since when and why.
- **`metadata`: a slow HTTP model source is given up at its deadline.** With a source of `type = http` whose answer came slowly,
  the read could last until the answer ended, past `read-timeout-ms`, and hold the refresh for as long. One limit stays: in
  an answer with a length or in chunks, a read that began just before the deadline can last one more `read-timeout-ms`.
- **`automation`: a request for a workflow run is checked before it starts.** The world must declare the client
  (`def client`), a deployment and a grant, and everything the run uses must be approved. `POST /automation/requests` has new
  answers for it, all listed in the [reference](docs/reference/units/automation.md#who-may-ask-for-a-run). A client that may
  impersonate sends its user's token in `X-Ttr-On-Behalf-Of`. A workflow with a step this version cannot carry out is
  answered `501 workflow_not_supported`, which was `404 workflow_unknown`. `dryRun` and `slot` in a request are
  refused with `400`; before, they were passed over.
- **`automation`: approvals of workflows, rule sets and shared contexts.** `POST /automation/dev/approvals` takes them, and no
  longer takes `program`; `scripts/approve-all.sh` sends none. Approvals of programs that are stored stay.
- **`automation`: more is checked when a commit is loaded.** Refused are now: a step whose activity is of another kind, a loop
  without its closing task, a task that waits for nothing or is of a kind no step has, one client id declared twice, two
  deployments of one name, a deadline that cannot be read. The database gets a new table, `automation.admission_refusals`.
- **`automation`: only bundles of version 5 are loaded.** A bundle whose `manifest.json` has `schemaVersion` 3 or 4 is passed
  over and named in the warnings of `POST /automation/refresh` (a new field of its answer), the descriptor and the log; the
  rest of the commit loads. A deployment whose program runs such a recipe is no longer served. A bundle of version 5 that is
  wrong refuses the whole commit, as before.
- **`automation`, `metadata`, `resolver`: the grammar is 0.23. Breaking for a model with programs.** The three units read
  models with `tatrman-grammar` and `ttr-metadata` 0.23.0. A model that still has `def program`, a grant or a deployment with
  `program:`, or `def approval program` has load errors: `automation` refuses its commit, `resolver` logs them and
  serves on. **Take them out of the model first, then update.** `metadata` serves the new kinds, for example `operation`,
  `llm_call` and `client`, among its objects; the export `defs.json` names the grammar 0.23.
- **`automation`: a lower `automation.engine.longestStepSeconds` no longer takes a stored bundle out.** It judges only
  commits that are loaded for the first time; before, the replicas could not load the served bundle after the change.
- **`automation`: two replicas that start together on an older database both come up.** One of them ended at a migration
  that the other had just run, and came up only when it was started again.
- **`automation`: a workflow of only a `return`, or with a `do` as its first step, can run.** Its request failed.
- **`automation`: a restart alone does not bring a commit compiled anew.** The service starts with the bundle it has stored.
  After the update, compile the repository to version 5, then call `POST /automation/refresh`, or let the poll do it.
- **`automation`: the stored files of a bundle are deleted** a day after it was last served, unless an unfinished run needs
  them. `automation_refresh_total` has a new `outcome`, `not-followed`: a replica could not load what the others serve.
- **`charon`, `transfer-core`: contract change, a failed write into a table says what became of the rows.** Every such
  failure was answered `endpoint_unavailable` (`UNAVAILABLE`) with "move not started", also when the commit had been carried
  out and only its answer was lost. A caller that repeated the append could store the rows twice. Two codes are new:
  - `write_refused` (`FAILED_PRECONDITION`): the database refused the table, the rows or the commit, nothing was written.
  - `commit_outcome_unknown` (`UNKNOWN`): the commit was sent and nothing proves what became of it, the rows may be stored.
    **Do not retry on it**; look at the table first.

  `endpoint_unavailable` stays for a database that cannot be reached or is lost before the commit. What the database refuses,
  which was answered with it, now answers `write_refused`. A status **without** a response message, such as
  `DEADLINE_EXCEEDED` or an `UNAVAILABLE` that gRPC gives by itself, is to be treated like `commit_outcome_unknown`; that was
  so before. A failure to close the source after the commit no longer hides the result. A target name that is no identifier
  answers `invalid_identifier` (`INVALID_ARGUMENT`).

  `transfer.proto` is unchanged: only the library and the answers change. In Kotlin, `CharonError` has the variants
  `WriteRefused` and `CommitOutcomeUnknown`, so an exhaustive `when` over it needs two more branches.

- **`charon`: a failed move no longer deletes a value that was in Redis before.** In every version so far, when a
  move to a `redis` target failed before charon had set anything, because its source broke off or was too large, the clean-up
  deleted the key all the same, and the older value was lost. The value and its schema fingerprint are now set in one step: a
  write that fails leaves both older ones. **The Redis user now needs the right to run `EVAL`** (the default user has it); without it a move into Redis
  answers `write_refused`. The [reference](docs/reference/units/charon.md) lists the commands for an ACL.
  **Redis 7.0 or later is needed**; an older one refuses every such write, and the move answers `write_refused`.
  **Redis needs more memory for a write than before:** without `maxmemory` allow seven times the largest value (measured up to
  6.0 times, before 5.2), with it give the container `maxmemory` plus three times the largest value. A Redis in cluster mode refuses the script unless the key has a
  hash tag.
- **`charon`: an object store that asks for no key can be used. Contract change.** With `CHARON_S3_ACCESS_KEY` and
  `CHARON_S3_SECRET_KEY` both empty, requests now go unsigned. Before, the AWS SDK looked for credentials by itself, and where
  it found none, every request to the store failed. **An installation that relies on that search (the variables
  `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`, a profile file, an instance's role) must set
  `CHARON_S3_SDK_CREDENTIALS=true`.** Else its requests go unsigned; for the two variables a
  warning at the start says so. One key without the other now stops charon at its start.
- **`charon`, `transfer-core`: contract change, a store that refuses is no longer answered as "does not exist".** `Describe`
  answered `exists=false`, and `Evict` answered as if all was done, also when the store had refused the request or failed. They
  now answer with an error: `store_refused` (`FAILED_PRECONDITION`, new) or `endpoint_unavailable` (`UNAVAILABLE`).
  - **What a caller notices:** one that builds an object anew on `exists=false` no longer does so because of a refusal, and
    must handle the error. `exists=false` and `existed=false` now mean that the store has said so.
  - `Evict` of a prefix says in its error how many objects were deleted. A repeat takes the rest.
  - A store that cannot be reached gave a bare `UNKNOWN` for these two, as did any failure in a move of an object onto itself.
    The latter now answers `source_not_found`, `store_refused` or `endpoint_unavailable`.
  - Amazon S3 answers `403` for a missing object when the identity may not list the bucket. That is now `store_refused`.
  - In Kotlin, `CharonError` has the variant `StoreRefused`, so an exhaustive `when` over it needs one more branch, and
    `EndpointUnavailable` has a second value, `outcome`, by default "move not started".
- **`charon`, `transfer-core`: contract change, late failures on object storage, Redis and workers are answered truly.** They
  could answer `endpoint_unavailable`, "move not started", although the data was stored. They now use the codes of the entry
  above: `write_refused` when the store, Redis or the worker itself refused, `commit_outcome_unknown` when nothing proves what
  became of the write. On these targets a repeat of the same move is safe after either code: it replaces the data.
  - A temporary object that cannot be deleted no longer fails the move.
  - An object and its retention tag now appear in one step. Before, a tag that could not be set failed the move after the
    object was stored.
  - A source that cannot be opened (a database or a store that is not there) answers `endpoint_unavailable`. It gave a bare
    `UNKNOWN` without a response message.
  - A worker without a workspace answers `worker_op_unsupported` (`UNIMPLEMENTED`) for a move into it.
  - The texts of `WriteRefused` and `CommitOutcomeUnknown` no longer speak of a database, nor of an answer that did not come.

- **`charon`, `transfer-core`: `max_bytes` can no longer raise the server's size cap.** The contract always said that it can only
  lower it, but charon took the request's number as it was. The smaller of the two now applies; a larger `max_bytes` is no
  error, and `byte_cap_exceeded` says when it was the server's cap that stopped the move.
  - The finished value for object storage and Redis is held to the cap too, before it is sent. Rows of a database were counted
    without the header of each batch: with `chunk_rows` 1 a counted 9 kB became a value of 160 kB. A move just below the
    cap may be refused now.
  - `charon.move.max-bytes-default` is read now. It was in the configuration without effect, and the cap was always 128 MiB.
  - In Kotlin, `CharonError.ByteCapExceeded` has a third value, `serverCap`, by default `false`.

- **`charon`, `transfer-core`: large moves at the same time no longer use up charon's memory for good.** After three moves of
  58 MiB at once, every large move failed until a restart, while the probes said that all was well. All moves now share one
  budget, and a move waits for its room, up to 30 seconds and no longer than its caller.
  - New code `memory_exhausted` (`RESOURCE_EXHAUSTED`): there was no room, nothing was written, and the text says whether
    trying again later can help. In Kotlin, `CharonError` has the variant `MemoryExhausted`, so an exhaustive `when` over it
    needs one more branch.
  - `chunk_rows` below 1000 is raised to 1000 (`charon.move.min-chunk-rows`). Every batch takes at least 32 kB for each
    column, so 20,000 batches of one row took all memory. The rows stay the same.
  - What is sent to a worker is held to the size cap with the schema that every batch repeats, and reading a worker's
    frame stops at the cap. Before, a frame of 900 kB could send 502 MB.
  - `/health` and `/ready` answer 503 when memory is lost that only a restart brings back. Load alone never does that.
  - Steady large moves between object storage and Redis got the container killed, although Java stayed inside its limits.
    The image now sets `MALLOC_ARENA_MAX=2`, and a value read from Redis is let go before the finished one is built.
  - While Redis is away or silent, charon no longer keeps the values of writes that have failed. It waits for the connection
    before it hands a value over, and lets a sent one go at the time limit. A connection that takes nothing for that long
    is made anew.
  - A table read during whose start memory runs out gives its database connection back.
  - Values with rows of 200 characters now move into object storage up to the cap of 128 MiB on the chart's default limits;
    before, 72 MiB failed. Not solved: one with a few numbers a row, as charon makes it from a table, is refused from about
    93 MiB on, because Arrow rounds its buffers up when it reads it.
  - Not solved: reads of large tables beside other large moves are often refused with `memory_exhausted`. How much memory
    the container takes then is in the entry on the image above.
  - A value that object storage refused is let go when the move ends. Before, the thread that had sent it kept it.
  - When memory runs out in the middle of an answer of Redis, charon makes a new connection. Before, every later move from
    or into Redis failed until a restart.
- **`charon`: a move with the write mode `CREATE` works on PostgreSQL.** When the table did not exist, the move failed with
  `endpoint_unavailable` and "current transaction is aborted": the look for the table had failed inside the transaction, and
  PostgreSQL refused the `CREATE TABLE` after it. The table is now made and filled. A `CREATE` into an existing table is
  refused as before.

- **gRPC header values no longer appear in the logs.** At DEBUG, gRPC's shaded Netty transport logs every HTTP/2 frame with
  its headers, a caller's `authorization` included. `metadata`, `lex-matcher`, `grounding-mcp`, `worker-postgres`,
  `worker-mssql`, `lex-matcher-mcp`, `meta-mcp` and `nlp-mcp` now keep that logger at INFO, as the other services do.
  In `logging-config`, `OutgoingCallLoggingInterceptor` prints the names of a call's headers and no longer their values.

- **`query`, `validate`: a stored procedure call has a policy.** Both now know the plan's `ProcedureCall` node
  (`ttr-plan-proto` and `ttr-translator` 0.15.0). A caller may execute a procedure only when a rule in `validate.policies`
  names it: `match { type = "procedure", connection, name = "schema.name" }` with `roles`. Without a rule the call is denied
  with gRPC `PERMISSION_DENIED`, also for the administrator's role. New message codes: `procedure_plan_changed`,
  `procedure_not_decided` and `procedure_request_invalid` from `query`, `no_procedure_worker` from `dispatch`,
  `procedure_not_at_edge` from `query-mcp`. Existing policies and requests behave as before.

- **`dispatch`, `worker-postgres`: a stored procedure call is executed.** The worker runs it as one `CALL` in a transaction
  of its own and answers one row: the code, then the declared outputs. An error message in the answer says that nothing
  of the call stayed; a gRPC status says that nobody knows. What a consumer can notice:
  - `worker.v1.GetCapabilitiesResponse` has `procedure_connections` (12): the connections a worker executes procedures on.
    Every connection of `worker-postgres` that may write and has no tenant is listed, so **roll `validate` and `query`
    before the worker**.
  - `common.v1.ResponseMessage` has `target_code` (7): the target system's own error code, here the SQLSTATE.
  - New message codes: `procedure_failed`, `procedure_shape` and `procedure_not_started` from `worker-postgres`;
    `procedure_connection_missing` and `procedure_connection_mismatch` from `dispatch`, which also gives
    `procedure_shape` for a call under another plan node.
  - The charts of both units have `networkPolicy`, off by default, which closes the gRPC port to all but its one caller.

- **`worker-postgres`, `charon`: a refused commit is no longer answered as written.** When a deferred trigger fails at the
  commit with SQLSTATE `26000`, or because a cached plan has changed, the PostgreSQL driver sends the commit again and reports
  success. A row write was then answered with its row counts, and an append by charon with a `MoveResult`, although
  nothing was stored. The row write now answers `row_writes commit: …`, as for every other failed commit, and charon answers
  `write_refused`.

- **`dx-fixtures`: in the `hartland-mini` pack, every section of a product sheet is linked to the sheet's item.** The feed
  `mini-rag` has three more steps: `classify-sheet`, `sheet-mentions` and `sheet-item`. A section that does
  not name the item, such as a table of dimensions, now carries it as a `Mention` with `kind: sheet_item`,
  `linkMethod: inherited` and no span. What a consumer can notice:
  - The steps ask no language model and embed nothing. They need the language service with the pipeline
    `hartland-mini-mentions` and its name lists, which so far only `mini-extract` used.
  - The link comes from the item's name and carries no member. Nothing checks the name, so the feed is for product
    sheets only.
  - No other step's version changes, so loading the pack opens no job. A document loaded before gets the steps by a
    reprocess, for example of `lemmatize` with the scope `{"feed":"mini-rag"}`.
  - A sheet that names two items gives both to every section.
  - The golden files of the two sheets have `sectionKind`, `mentions` and a new key, `sheetItems`.

- **`automation`: the ground for workflow runs.** New routes `POST /automation/requests` and
  `GET /automation/requests/{runId}`; no workflow is served yet, so a request answers `404 workflow_unknown`. An embedded
  workflow engine starts with the service. Migrations V18 and V19 add columns to `automation.runs`, the table
  `automation.effects` and the schema `engine`; the database user must be able to create a schema, as before. The
  service opens up to 19 more database connections at the default `automation.engine.threads` = 10 and does not start on
  a database that refuses `idle_in_transaction_session_timeout` = 0. Two threads of the service's own seal a run at its
  deadline (`automation.engine.deadlineThreads`, `deadlineEveryMs`). A database statement that gets no answer for
  `automation.engine.longestStepSeconds` (120) and 30 seconds more now fails instead of waiting for good.

- **`automation`: a bundle is kept in the ledger and shared.** A refresh stores the files it loaded and serves them on every
  replica. What an operator can notice:
  - **A restart no longer picks up a newer commit.** It serves the bundle that was served before. Use
    `POST /automation/refresh` or the poll. The first start of this release reads git once.
  - Migration V20 adds the tables `automation.bundle_files` and `automation.served_bundles` and the column
    `automation.bundles.author`. A bundle's files stay in the database.
  - On a stop signal the service answers everything but reads with `503 draining` and waits for workflow steps in flight, up
    to `automation.engine.longestStepSeconds` (120). Give the pod a grace period of 30 seconds more.
  - `automation.replicas` (`AUTOMATION_REPLICAS`) above 1 needs a shared staging store.

- **`automation`: a caller no longer opens, evaluates or closes a run. Breaking.** These calls answer `404` now:
  `POST /automation/recipes/{r}/runs`; under `/automation/runs/{id}/` the calls `evaluate`, `parts/{name}`,
  `islands/{name}`, `outputs/{output}`, `routes/{route}/details/{context}`, `actions/{a}/perform`, `actions/{a}/outcome`,
  `close`, `revert` and `digest`; `POST /automation/deployments/{d}/actions/{a}/perform`; and
  `POST /automation/dev/runs/{id}/held/{group}/commit` and `reject`.
  - **Before this version is rolled, every caller of the removed routes is switched.** No workflow is served yet, so no
    recipe runs on this version.
  - Past runs stay readable: status, protocol, batch, stored route rows and the list. `POST /automation/query` and
    `POST /automation/dev/approvals` stay too. A route without stored rows now always answers `409 run-closed`, also for a run
    that is still open; before, it could be `503 run-abandoned`, `410 staging-released` or `409 close-not-ready`.
  - **Decide the held groups before this version is rolled.** No call can decide one afterwards. A run that an older version
    left waiting for such a decision becomes `failed` at the first upkeep pass: its undecided rows are recorded as rejected,
    and nothing is sent.
  - A run that an older version left open is marked abandoned at its deadline. That now includes a run that was interrupted
    while it wrote the hold of an expired approval; its unanswered rows stay unknown and never count as applied.
  - Update from an older version with the strategy `Recreate`, the default. A rolling update runs both versions side by side
    for a short time.
  - The setting `automation.runner.workers` (`AUTOMATION_RUNNER_WORKERS`) is gone and ignored if set. No migration; no table
    is dropped.
  - The spans and logs of a recipe's evaluation and of its writes (`automation.write`) are gone with the calls.

- **`n8n-nodes-tatrman` 0.3.0: the Tatrman Run node is removed**, since the service no longer serves its calls. The Tatrman
  Trigger node stays. `scripts/debug-run.sh` is removed for the same reason.

- **`automation`: the chart runs several replicas.** `automation.replicaCount` above 1 and the strategy `RollingUpdate` render
  when the new `automation.staging.kind` is `redis` or `seaweed`. The defaults stay one replica, `Recreate` and `local`.
  - With `Recreate` the service is away for a short time at every update, as before.
  - The pod's grace period is now 150 seconds (`automation.terminationGracePeriodSeconds`), so an update can take that long
    while a workflow step is in flight.
  - A staging store set through `extraEnv` or `configFragment` keeps working with one replica.

- **`worker-docproc`: a run that ends with an unexpected error keeps a fixed sentence and a number.** The run keeps the
  class of the error, the sentence and the number. The worker's log has one line with the same number and the details.
  The worker's own codes, and an answer that docwh-store gave, are kept as they were. A load that ends with one of the
  worker's own codes keeps that code now, where only the class stood. Errors that are stored already do not change.
- **`docwh-pipeline`: an abort stops a job's queued steps.** Before, `AbortJob` only marked the job, and what was queued
  still ran and cost. Now every step no worker holds is cancelled (`STEP_FAILED`, `job/aborted`) and its message
  removed. A step a worker holds runs to its end; nothing starts after it. The job's `detail` gives both counts. An
  approval or a promotion still going on stops at the next document. Documents the job had promoted keep their steps.
  `RetryStep` and `RetryPlan` on an aborted job's plan answer 409 `job/aborted`. The first start of this release also
  cancels what jobs aborted earlier have left open. No migration.

- **`docwh-pipeline`: a cost limit for each run of `compile`.** `budget.max_cost_per_run_usd` in the manifest of a
  `compile` family is now enforced: a call that could pass it is not made, and the step fails with
  `compile/cost-limit`. It needs `DOCWH_PIPELINE_LLM_GATEWAY_PRICE_IN_PER_M`, `DOCWH_PIPELINE_LLM_GATEWAY_PRICE_OUT_PER_M`
  and `DOCWH_PIPELINE_COMPILE_MAX_OUTPUT_TOKENS`; a pack that states the limit without them fails every `compile`
  with `compile/limit-not-configured`. A pack without the limit behaves as before. With or without it, `compile` now
  reports its tokens, model and cost, so `pipeline_run_cost_usd{family="compile"}` is no longer empty. An
  answer cut at the cap has the new status `degraded (output cap)` in the run's artefact, beside `degraded`.

- **`docwh-pipeline`: an unexpected error is answered and stored as a fixed sentence and a number.** This holds for the
  answers of its HTTP and gRPC interfaces and for the error that a run or a step keeps. The service's log has one line with
  the same number and the details. The service's own refusals, and a refusal of docwh-store with its code, are kept as
  they were. Of any other answer of docwh-store or the LLM gateway the request and the status are kept. Errors that are
  stored already do not change.
- **`docwh-pipeline`: a job's estimate says what it leaves out.** `cost_estimate_usd` counts a step that the promotion
  runs again twice. The job's `detail` names the families without a limit and gives the sum with every retry used. The
  `estimate` in the answer of a withdrawal has the same text as `detail`.

- **`docwh-pipeline`: a withdrawn document is no longer counted in a reprocessing job.** Its steps stay at the versions
  they ran with, so after a pack change every start found it out of date again and opened another estimated job, which
  also took in the live documents of its subject. Now a detected change, a reprocess and the rebuild a withdrawal
  prepares leave withdrawn documents out: `documents`, the affected list and the cost estimate cover the live ones
  only, and a change that only withdrawn documents are behind opens no job. A job estimated before the withdrawal is
  unchanged; at its approval the document is marked `skipped`, as before.

- **All translation steps of a question use one model.** Translate names the model it answered from: a new field
  `model_identity` in `ParseResponse` and `DetectSchemaResponse`, additive, set on refusals too. It is a mark to compare
  for equality, not a version. `query` compares the marks within one question. What a caller of `query` can notice:
  - If the model changes while a question is translated, the question is asked again from the start, once. If it changes
    again, the question is refused `translator_unavailable` with "The model changed while the question was translated; ask
    again." Nothing has been dispatched then, no write either. The counter `query_model_changed_total` has both cases
    (`outcome` = `asked_again` or `refused`).
  - A kept plan of a question over tables belongs to the model it was compiled from, by that mark. Callers that send
    different versions in `context.model_version`, or none, now share it. `current_model_version` in the cache status is
    the mark.
  - Query needs Translate reachable for every question, so that a question always runs against the present model. When
    the schema step gets no answer, `Run` refuses with `detector_unavailable`, as `Compile` does; it said
    `detection_failed`. A verdict on the question (ambiguous, unknown or mixed names) stays `detection_failed`.
  - Plans are kept for SQL only. A stored plan, the transformation DSL and the DataFrame DSL are translated each time. For
    a stored plan that is a few milliseconds on a usual question.
  - With an older `translate`, which names no model, `query` compares nothing and keeps no plans. The two can be
    updated in any order.

- **`docwh-pipeline`: a withdrawal prepares its subjects' rebuild.** After `POST /v1/documents/{documentId}/withdraw`
  is `done`, one reprocessing job is estimated over all the document's subjects, from the pack's first subject-level
  families, and left `JOB_ESTIMATED` for a person to approve. The answer's new `rebuild` names the job, or says why
  none was prepared: `refused` (`job/overlap`, with the open jobs that hold one of the subjects' documents and the
  `pendingSubjects`), or `skipped`. A new body field `"prepareRebuild": false` opts out, to batch several withdrawals
  into one `/v1/reprocess`. A repeat answers the same job. Nothing about the rebuild undoes or fails the withdrawal.
  Migration: `db/catalog/V6__withdrawal_rebuild_job.sql` adds the nullable `rebuild_job_id` to `document_withdrawals`.

- **`docwh-pipeline`: a subject's later live round retires its earlier rounds.** Before, every live round of a subject
  kept its consolidated output active, so readers saw the Records of all rounds. Now a live round's answer supersedes
  the same family's run of every earlier live round of the subject, in the document store and in the pipeline. A round
  that answers after a later one is retired at once, and its steps that have not started are skipped. A later round's
  `record-etl` step waits while an earlier round's is still running. A promoted reprocessing job retires every earlier
  live round, not only the newest. `record-etl` families are not retired: they load nothing.

- **`docwh-pipeline`: `POST /v1/subjects/retire-earlier` retires earlier live rounds left active by an earlier
  release.** Body `{"dryRun": true|false, "subjectIds": [...]}`; `dryRun` is required. It needs `docwh-operator` and a
  person's bearer; the service token is refused (`auth/person-required`). A dry run lists the runs and changes nothing;
  the call is safe to repeat.

- **`docwh-pipeline` refuses a pack whose `compile` family does not run per document (behaviour change).** A pack with
  a `compile` at `unit: subject` or any other unit but `document` loaded before; it is now refused with
  `manifest/compile-unit`. A compile's pages are not tied to the run that loaded them, so each live round of a subject
  would leave its own pages and nothing could retire them. Compile at `unit: document`.

- **`docwh-pipeline` — withdraw a document.** A new `POST /v1/documents/{documentId}/withdraw` with
  `{"reason": "…"}` withdraws every version of a registered document. It needs a person with `docwh-operator` who sees
  the document's mart; the service token is refused (`auth/person-required`). While a run of the document or of a
  subject it belongs to is in flight, the request is refused with 409 `document/runs-in-flight`. The catalogue and the
  pipeline mark the versions `withdrawn`, then `docwh-store` removes the document (`POST /load/withdraw`); a failed
  Store call leaves the withdrawal `pending` and the same request completes it. Afterwards no run starts for the
  document, it is no subject's member, and a registration of any of its versions is refused (`asset/withdrawn`). The
  catalogue rows, the staged bytes and the run history are kept. Needs the `docwh-store` release with
  `POST /load/withdraw`. Migration: `db/catalog/V5__document_withdrawals.sql`.

- **A new model is served only when its stored queries are parsed.** Metadata loads a model first and parses its stored
  queries after that. If Translate read the model in between, every question about an entity over a stored query was
  refused (`PlanNode case 'NODE_NOT_SET' …`) until Translate's next poll, up to 10 minutes. Now:
  - Translate keeps the model it has and asks again every 5 s until the queries are parsed, for at most
    `METADATA_UNPARSED_LIMIT_SECONDS` (120). After that it takes the model, warns with the names of the queries, and says
    so on `/status` (`model_taken_unparsed`, `unparsed_query_count`, `waiting_for_parse`). A query that fails to parse
    holds nothing back. This also works with an older Metadata.
  - Translate's `POST /refresh` answers 202 with `status: waiting` in that moment. It answered 200 and took the model.
  - A question that needs a stored query without a plan is refused with `saved_query_not_parsed` and the query's name.
  - Metadata's `/ready` waits for the first model's queries too, for at most 120 s. `/status` has `queries_unparsed` and
    `ready_note`. A later model never takes the service out of readiness.

- **docwh-store — withdraw a document.** A new `POST /load/withdraw`, for the service credential only, removes one
  document's sources, units, annotations, vectors, memberships, full-text entries and live-graph nodes in one
  transaction. A page derived only from that document goes too; a page shared with another document stays. The
  pipeline's catalogue row and the staged bytes are not removed, nor is the standby graph arm. No migration.

- **`query` compiles a question over entities on each request.** It no longer keeps the first-pass plan of such a
  question, so a repeated question is always built from the model that is served now. Its answers carry `cache_miss`, and
  the receipt says `cache_hit: false`. The compiled plans of questions over tables are kept as before.

- **New artefact `org.tatrman:dx-fixtures`:** the document extraction fixtures, released whole as resources under
  `dx-fixtures/` with a sha256 index (`dx-fixtures/INDEX.sha256`). The work-item, completion and Store wire samples,
  the structural type registry and schemas and the `hartland-mini` pack now have one source,
  `shared/proto/fixtures/dx`; `worker-docproc`'s tests read it in place instead of their own copy. A repository that
  tests against these fixtures depends on this artefact instead of keeping a copy.
- **The `hartland-mini` fixture pack labels review sections by the connector's fact.** `classify-sections` reads
  `Import.review` and calls the section that carries one `review_body`. It asked for a metadata key that the split does
  not write, so every review section was labelled `claim_body`, and `normalize-review` and `review-extract` found
  nothing to do. A classification now waits for `import`. If the `import` step fails for good, the classification and
  what follows it (the mentions, `compile` and `embed-chunks`) wait as well, so the document is not embedded until that
  step is retried; the retry releases them all. A review registered without facts is still `claim_body`.
- **In the same pack, `review-extract` names the decoding profile `reasoning-low`** instead of its own numbers.
  Both families get a new version hash, so a `docwh-pipeline` that starts with this pack estimates a reprocessing job
  for the documents it already holds. The service that runs `review-extract` must know the profile.
- **New in `dx-fixtures`: `split-units.json`**, the metadata and the anchored facts that the split writes for each
  document of the pack.
- **The `hartland-mini` fixture pack: `llm-mentions` names the decoding profile `reasoning-low`** instead of its own
  numbers, and its prompt says what counts as a product mention and which fields stay null. Only `llm-mentions` gets a new
  version hash. A `docwh-pipeline` before 0.13.0 refuses this pack; the service that runs the family must know the profile.
- **An `llm-extract` manifest can name a decoding profile:** `decoding: { profile: reasoning-low }` instead of
  `temperature`, `seed` and `max_output_tokens`. The values behind a name are the configuration of the service that runs
  the family, so `docwh-pipeline` accepts any well-formed name and does not check that it exists. A manifest that has a
  profile and one of the numbers is refused (`manifest/schema`). Manifests with numbers stay valid and keep their version
  hash. The schema travels in `org.tatrman:dx-protocol`; a `docwh-pipeline` from before this change refuses a pack that
  names a profile.
- **`docwh-pipeline`: a failed shadow step no longer holds back a reprocessing job.** `PromoteJob` promoted a document
  only when every step of its new plan had succeeded, so one failed mentor or auditor run kept all the document's new
  output from going live. Now only the other steps count, for a document and for a subject's round. The plan still reads
  `PLAN_PARTIAL` and the step `STEP_FAILED`, and the step can be retried. A failed step of any other role holds the
  document as before. A family that was demoted to mentor or auditor in the same job loses its old live output even when
  its first shadow run failed.

- **docwh-mcp — a refused call carries `errorCode`, and the chart sets the advertised address.** A refusal (an invalid
  argument, a mart the caller may not read, a caller that is not authenticated) now has an `errorCode` field beside
  `error`, with the same string, so the pod log shows the code; `error` and `detail` are unchanged. The chart sets
  `DOCWH_MCP_SERVICE_ENDPOINT` to the release's own service in its namespace unless `extraEnv` already names it; an
  estate that sets the full address renders as before.

- **docwh-store — retrieval ties go to a match, not to a walk-only neighbour.** When two candidates reach exactly the
  same fused score, one with a match of its own (a vector or keyword signal, or a mention of a concept the call named)
  now ranks before one the structural walk reached alone; before, the graph-led candidate won the tie. A tie between two
  matches is decided as before: the graph-led one, then document order. No score, label, grounding rule or response
  field changes: only the order within an exact tie, and with it which passages fill the last places of a short answer.

- **connect-openmetadata 0.1.5 — its own small image.** The image no longer builds on OpenMetadata's
  `ingestion-base:2.0.6`, which brought about 430 packages the connector never imports, among them `brotli` 1.2.0
  (CVE-2026-111497, critical). It is now our `python:3.13-slim` base, pinned by digest, with exactly the packages of
  `connectors/openmetadata/uv.lock`, so the tested lock is what runs. The SDK stays `openmetadata-ingestion` 2.0.6.0,
  equal to the server; the user stays `openmetadata`, uid and gid 1000; the entry point is unchanged. Python moves from
  3.12 to 3.13, and the runtime carries no pip. A scan with Trivy 0.77.0 (linux/amd64) finds no critical and no high in
  the connector's packages; the high findings left are the base image's Debian packages, unfixed upstream.

- **The `docwh-postgres` image is built on Debian 13.** Debian 12 has no fix for critical findings in its SQLite and
  zlib packages. PostgreSQL 18.7, pgvector 0.8.7 and Apache AGE 1.8.0 are unchanged, and a data directory written by the
  previous image opens on it. A database created with a libc locale other than `C` warns of a collation version mismatch
  (the C library moves from 2.36 to 2.41): rebuild its indexes on text, then run
  `ALTER DATABASE … REFRESH COLLATION VERSION`. A database in the `C` collation, the CloudNativePG default, is
  unaffected.

- **ER-to-DB translation preserves the namespace of explicitly mapped tables in the plan.** This adopts Core grammar and
  metadata 0.22.22 with translator and plan-proto 0.14.6. PostgreSQL SQL continues to use unqualified table names and
  rejects statements in which distinct tables would resolve to the same unqualified name.

- **`doc-parser` reads HTML with jsoup 1.24.1 instead of 1.17.2,** and `docwh-pipeline` with it. This ends the reports of
  CVE-2026-75140 and CVE-2026-71497. The library passes jsoup on, so your build is lifted to it. Ordinary pages give the
  same tree, also pages without a doctype and XHTML. Broken or rare markup is now read as browsers read it:
  - `&nbsp30` and `&notit;` are a space with `30`, and `¬it;`. They were left as typed.
  - A null character is dropped, and `&#0;` becomes U+FFFD. Both were kept.
  - In a page whose `<title>` is never closed, everything is the title and the page has no text. `docwh-pipeline` logs a
    warning for every document it stores without text.
  - In a `<textarea>` that is never closed, tags stay as text.
  - Text in a table outside its cells comes before the table. It was joined to a cell.
  - `<![CDATA[x]]>` in HTML is a comment. It was text.
  - A `<main>` in an open paragraph is a block of its own.
  - The text in `<iframe>`, `<noframes>` and `<noembed>` is left out. It was kept, with its tags. A page of frames that
    has text only in `<noframes>` has none now.
  - A Windows line break right after `<pre>` is dropped, as `\n` was before. The prompt of an `<isindex>` is dropped too.
  - An end tag without its bracket (`</i</dt>`) no longer closes anything, so headings and tables after it can end up in
    one paragraph.

  Stored documents stay as they are. If a split of a document from before the update is repeated after it, and one of
  these changes gives the document another number of sections, the split is refused with `split/tree-mismatch`.

- **Container images say what they were built from:** `org.opencontainers.image.source` and
  `org.opencontainers.image.revision`, the commit, on every image built by the release lanes from now on.

- **`org.tatrman:dx-protocol` brings SnakeYAML 2.5 instead of 2.4.** Its pack reader accepted and returned the same on
  everything tried, and every service here already ran 2.5.

- **The `org.tatrman:*` libraries and all JVM services build with Kotlin 2.5.0.** What a consumer of the libraries can
  notice:
  - From the next release on, the published libraries carry Kotlin metadata 2.5.0, so a consumer needs Kotlin 2.4 or
    newer. This was shown by building two consumers that stayed on Kotlin 2.4.21, with all their tests. Move to 2.4 or
    newer before you take that release.
  - The libraries bring `kotlin-stdlib` 2.5.0 instead of 2.4.21. No other dependency moves, and our own APIs are
    unchanged.

- **`automation` no longer logs JGit's DEBUG lines.** They filled the first 3 MB of the log, and the telemetry, within
  seconds of every start. JGit's warnings and errors stay, and the service's own lines are unchanged.

- **`BatchLemmatize` fails when its engine fails.** With an engine that takes one text at a time (Stanza, or a language
  model standing in), a failure came back as a successful answer with empty lemma lists, naming the engine as used. A
  caller could store those as real. The call now ends with `UNAVAILABLE` and the engine's name and reason, and `nlp`
  logs one warning. One failed text fails the whole call. With MorphoDiTa the call already failed, but as `UNKNOWN`; it
  is `UNAVAILABLE` there too. The messages of the contract, `Analyze`, and the empty answer for a text without words are
  unchanged.
- **`nlp`: the reason of a failed language-model engine no longer quotes the text.** When the model's answer could not be
  used, the reason named the word it failed on, or the whole token. That went into `Analyze`'s messages, the status of
  `BatchLemmatize` and the log. It now says which token or entity it was, how long, and where. The codes are unchanged.
- **`ttr-nlp` and `nlp`: a broken answer of an engine is an engine failure.** When an answer broke off, or was not a JSON
  object, `BackendClient` let the error of the HTTP library or the JSON parser through. It now raises `BackendError`,
  and asks again when the answer broke off. `BatchLemmatize` with MorphoDiTa ends with `UNAVAILABLE` and the reason in
  these cases, the same as for an HTTP 500; it was `UNKNOWN`.
- **The Stanza backend (`nlp-stanza`) uses only the models in its image.** It asked the internet for a newer model index
  at the first request of each language: without access every request failed, and with access a model found out of date
  was replaced at run time. This takes effect with the next `nlp-stanza` image.

- **The `worker-polars` and `worker-docproc` images start without internet access.** Until now every start built the
  worker again with a build tool from PyPI, and `worker-polars` installed its test tools as well. A start failed where
  PyPI could not be reached. A cluster that allowed this traffic only for these workers can close it. Ports, settings
  and answers are unchanged.

- **`automation` writes one INFO line for each run it abandons:** `run abandoned: run=… recipe=… reason=…`, whether it was
  a dry run, when it started, and the counts of rows that the run's protocol records. The reason is `deadline` or
  `key-reclaimed` (a new call with the same idempotency key). No row values, keys or callers are logged.

- **`automation_abandoned_total` counts abandoned Golem queries under `recipe="golem"`.** The label held the agent name
  that the caller sent, and each name made a series of its own. A dashboard or alert that filters on `golem:<agent>` needs
  `golem` instead. `automation_runs_total` already had it this way.

- **Security releases of the JVM libraries underneath.** The `org.tatrman:*` libraries and all JVM services build with
  Jackson 2.23.1, PostgreSQL JDBC 42.7.15, Micrometer 1.18.1, Ktor 3.6.3 and Parquet 1.17.1 with Hadoop 3.5.0. Guava
  33.8.0, json-smart 2.6.1, HttpCore 5.5.1 and BouncyCastle 1.87 are the lowest releases any service runs with. Our own
  APIs are unchanged. What a consumer of the libraries can notice:
  - A library that brings one of these in now carries its lowest release as a constraint, so a Gradle build that takes the
    library is lifted to it: Jackson through `data-formatter`, `grounding-lexicon`, `ktor-configurator`, `llm-client` and
    `logging-config`; Guava through `server-proto`, `proto-docwh`, `meta-client`, `transfer-core` and `data-formatter`;
    HttpCore through `llm-client`; BouncyCastle through `data-formatter`. Maven does not read constraints of a dependency:
    a Maven build sets these versions itself.
  - `db-common` brings PostgreSQL JDBC 42.7.15. That driver refuses a connection URL whose `ssl` is neither `true` nor
    `false`. `sslmode` works as before.
  - `data-formatter` writes Parquet files with the same schema and column ordering as before, so readers that do not know
    the newer ordering of Parquet 1.18 still open them. Files written by Parquet 1.14.3 read back the same values. Hadoop
    3.5.0 no longer brings log4j 1.2 and commons-collections 3.

- **The `nlp`, `golem-py`, `morph-studio` and `nlp-morph-tools` images are built on Debian 13.** Debian 12 has no fix for
  critical findings in its SQLite and zlib packages. `nlp` and `morph-studio` no longer contain a C compiler and are about
  100 MB smaller. Ports, settings and answers are unchanged. An image built on top of `nlp` gets Debian 13 with it, and
  has to install a compiler itself if it needs one.

- **Five document warehouse libraries join the `server-libs` set.** `org.tatrman:proto-docwh` (the Store and Pipeline
  wire contracts, depending on `server-proto`), `dx-protocol`, `pgmq-client`, `doc-parser` and `docwh-operator-auth`
  are published with the next `server-libs` tag, so services outside this repository can depend on them by
  coordinates. `pgmq-client`'s POM lists the PostgreSQL License of the vendored pgmq 1.13.0 SQL after Apache-2.0, and
  `dx-protocol`'s lists the MIT License of the PyYAML resolver patterns it adapts.

- **metadata 0.12.13 and translate 0.11.42 — a db table's physical schema on the wire (SB P2 S2.1).** At every load,
  Metadata reads the `[schemas.<handle>]` bindings of the `modeler.toml` at each `.ttr` source's checkout root: a git
  source's repository root above its `subdirectory`, or a filesystem source's `path`. `DbTableDetail` now carries the
  table's address as `database` and `db_schema` (`server-proto`, additive; empty = unbound). Translate writes a bound
  table under its physical schema for SQL Server and MySQL (`[Virtualni_Univerzita].[Studium]`). Postgres and DuckDB
  SQL is unchanged, bound or not. An unbound table keeps its handle (`[dbo].[X]`), and so does every table of a
  snapshot from an older Metadata. A root `modeler.toml` that cannot be read or parsed is a load error
  (`manifest-invalid`), so the strict swap keeps the source's last good version, as `ttr-metadata load --strict` fails
  it. Views, and `http` and `resources` sources, stay unbound.

- **Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.22.14 → 0.22.20; translator/plan-proto 0.14.4 → 0.14.5
  (SB P2 S2.0).** Core 0.22.20 reads a source's `modeler.toml` `[schemas.<handle>]` bindings into each `DbTable`'s
  `database` / `dbSchema`, and translator 0.14.5 adds `ModelTable.physicalSchema` for the SQL Server and MySQL schema
  spelling. Nothing here passes a binding yet, so loads and translated SQL are unchanged. Translator 0.14.5 changes
  `ModelTable`'s binary signature, and the grammar modules that build one (`ttrp-emit`, `ttr-concept`) work with it only
  from grammar 0.22.19, so both lines move in one pin. Rebuild JVM consumers of these libraries together. The next
  releases of `server-proto` and `grounding-lexicon` carry the move in their POMs: the first names `ttr-plan-proto`
  0.14.5 (`plan.v1` is unchanged), and the second brings `ttr-lexicon`, `ttr-snapshot` and `ttr-metadata` 0.22.20. A
  consumer taking either moves its grammar-bundle pins to 0.22.20 and its translator to 0.14.5 in the same move (SB-C9),
  and rebuilds its callers of `DbTable.copy`.

- **Kotlin, Ktor and MCP runtime upgrade (CR1).** The affected JVM modules build with Kotlin 2.4.21, Ktor 3.6.2 and OpenTelemetry
  1.68.0. The MCP servers use Kotlin MCP SDK 0.16.0. Run the SDK and the
  `server-libs` 0.14.0 web libraries together and rebuild JVM consumers of
  `logging-config` and `ktor-configurator` against the new versions.

  MCP runs use the SDK's default Host and Origin checks locally. The six Helm
  charts disable those checks for cluster service names. The SDK manages idle
  expiry and limits. A stale session ID returns HTTP 404 and requires a fresh
  `initialize`. A GET without a session ID returns HTTP 400.

<details>
<summary>CR1 image and library versions</summary>

| Image | Version | Changes |
|---|---|---|
| `automation` | 0.11.50 | Ktor and OpenTelemetry upgrade with Lettuce aligned to Netty 4.2. |
| `charon` | 0.11.31 | Ktor and Netty alignment for the Arrow and Lettuce paths. |
| `chrono` | 0.11.40 | Ktor and OpenTelemetry upgrade for the HTTP service. |
| `dispatch` | 0.11.3 | Ktor and OpenTelemetry upgrade for the HTTP service. |
| `geo` | 0.11.37 | Ktor and OpenTelemetry upgrade for the HTTP service. |
| `grounding-mcp` | 0.11.33 | SDK 0.16, shared streamable HTTP mount and concurrent grounding calls. |
| `health` | 0.11.31 | Ktor client and HTTP server upgrade. |
| `identity` | 0.9.1 | Ktor HTTP server and Keycloak client upgrade. |
| `lex-matcher` | 0.11.37 | Ktor and OpenTelemetry upgrade for the HTTP service. |
| `lex-matcher-mcp` | 0.11.37 | SDK 0.16, shared mount and concurrent matching calls. |
| `llm-gateway-internal` | 0.11.14 | Private image with the Ktor upgrade and Lettuce aligned to Netty 4.2. Streaming requests keep their explicit SSE Accept header. |
| `meta-mcp` | 0.11.37 | SDK 0.16, shared mount and concurrent metadata calls. The standalone fat jar uses ZIP64. |
| `metadata` | 0.12.11 | Ktor upgrade. The refresh endpoint retains UTF-8 in its negotiated JSON response header. |
| `money` | 0.11.37 | Ktor and OpenTelemetry upgrade for the HTTP service. |
| `nlp-mcp` | 0.9.2 | SDK 0.16, shared mount and concurrent analysis calls. |
| `query` | 0.11.37 | Ktor upgrade with the Arrow Flight and unshaded gRPC paths aligned to Netty 4.2. |
| `query-mcp` | 0.11.34 | SDK-managed session expiry and limits with the existing timeout key and open-session gauge. Concurrent calls retain their own caller identity. |
| `resolver` | 0.11.41 | SDK 0.16, shared mount and caller identity preserved across concurrent tool calls. |
| `translate` | 0.11.40 | Ktor and OpenTelemetry upgrade for the HTTP service. |
| `validate` | 0.11.37 | Ktor server and HTTP client upgrade. |
| `worker-mssql` | 0.11.3 | Ktor and OpenTelemetry upgrade for the worker HTTP service. |
| `worker-postgres` | 0.11.6 | Ktor and OpenTelemetry upgrade for the worker HTTP service. |

| Library | Version | Changes |
|---|---|---|
| `capabilities-client` | Internal | Ktor HTTP client and Kotlin logging upgrade. |
| `keycloak-auth` | 0.14.0 | Ktor client upgrade for token requests. |
| `ktor-configurator` | 0.14.0 | Shared mount and SDK-backed idle expiry. Rebuild callers of `mcpStreamableHttpWithSessionExpiry` and remove uses of its old registry return value or custom sweep arguments. |
| `llm-client` | 0.14.0 | Aligns its Ktor dependencies and verifies W3C trace propagation with the upgraded SDK. |
| `logging-config` | 0.14.0 | Its Ktor API dependencies now use 3.6.2. |
| `otel-config` | 0.14.0 | OpenTelemetry SDK 1.68.0 and compatible logging instrumentation. |

</details>

- **NLP open/paid split (OL W4 S2).** The open wheel and NLP image keep
  annotation, gazetteers, morphology and the installed-stage interface. Use
  the paid `nlp-rules` image for the bundled rules provider. A pipeline using
  `rules` on the open image gets `NLS-PACK-006`. The wire fields are unchanged
  and the open image reports zero loaded packs. Model cross-checks move from
  `ttr-nlp validate --model` and `ttrnlp.packs.validate_sources(..., model=...)`
  to the `ttr-nlp-rules` CLI and validator. The last verified open source with
  the engine is `85ab8bfe`. PyPI `ttr-nlp==0.10.1` retains the engine and old CLI.

- **chrono 0.11.39 — basic time grounding (OL W3 S3).** The open service and grounding corpus return to
  `b3f1e040`. Basic chrono grounds supplied time spans and omits the optional `scan` capability from
  `GetStatus`. `chrono/v0.11.38` was the last open TS image with phrase scanning.

- **Package-qualified YAML bindings (MW S4.4b).** Snapshot translation resolves authored table and filter bindings
  using their package. Tag scope includes each bound entity's generated filter query and reports mapped targets outside
  the selected scope. Same-name declarations in another package cannot satisfy a qualified binding.

- **metadata 0.12.10 — Core YAML loading update (MW S4.4p).** The grammar and metadata libraries move to Core 0.22.14.
  The loader retains package-qualified YAML binding references and parses scalar procedure declarations.
  The metadata service exposes procedure descriptors. Translator and plan-proto stay at 0.14.4.

- **metadata 0.12.9 — GET /model/layout?tags= (MW S4.3b).** Tag sets now select a computed layout from the same
  `ResolveTags` closure as the service, with `schema=er|db` (default `er`); callers wanting both make two calls.
  Layouts cache by normalized tag set and schema until the next registry snapshot, with a stable ETag per response.
  `name` plus `tags`, unknown schemas and blank tag members return 400. The grammar/metadata family moves from
  0.22.9 to internal Core 0.22.12, which also serves authored YAML layouts; translator/plan-proto remain 0.14.4.
  Rebuild JVM consumers together for Core's `LayoutFileRef` changes; the old-arity `copy` remains incompatible.

- **automation 0.11.46 — working_days due over the calendar (S2.9b, closes ttr-server#449).**
  A declared date-valued `due: working_days(n)` (literal, bound parameter or action default) becomes the n-th
  working day strictly after `as_of`'s date in the world's configured zone. `n = 0` means the first working day
  after that date. The Server reuses the governed calendar snapshot and requires its entity in `objectsRead`;
  no implicit read is granted. A short horizon refuses with `501 preview-unsupported`, `cause: calendar-horizon`,
  naming the wiring and `due`. Mixed-unit `case` due expressions remain named refusals (D-254).

- **metadata — the `yaml` source kind (MW-P4 S4.2; MW-P4 contracts §1, ✅D-MW-60).** `metadata.sources.<id>.kind`
  accepts `yaml` (`METADATA_GIT_KIND` / `METADATA_GIT2_KIND`; chart `metadata.gitKind`): a git or filesystem tree of
  canonical or dialect YAML, read through `ttr-metadata`'s `YamlFileSource` with the profiles of the tree's own
  `profiles/`. `profile` / `METADATA_PROFILE` (chart `metadata.profile`) applies only to a tree without `ttr.yaml`; both
  is a startup error on a filesystem source and a `profile_conflict` load failure on a git source. `meta.v1.SourceStatus`
  gains `kind` (16) and `profile` (17), `/status` `sources[]` gains `kind` and `profile`, and a strict-swap refusal
  names `ys/*` issues `file:line:col`. A CN promotion source whose tree profile or any content file's own `ttr` header names a dialect is
  `409 promotion_target_dialect`.
  `metadata.yaml.maxInputCodePoints` (`METADATA_YAML_MAX_INPUT_CODE_POINTS`, default half the heap at ~500 B per code
  point) fails the load with `yaml_input_budget` before the engine runs when the files dialect profiles read exceed it
  (a file's own header counts; canonical and `model.ignore`d files do not). For every
  source kind, an `er2db_entity` with `whereFilter: {sql: <c>}` is served as the query `<entity>__filter`
  (`SELECT * FROM <table> WHERE <c>`) and its mapping as that query; another form is a located warning, a name clash
  a load error (✅D-MW-67 (c′)).

- **automation 0.11.45 — `expect.due` days/weeks/literal lowered; working_days named (S2.9a, D-249; refs #449).**
  An action whose declared `due` column is a `date` (the stock `expect`) and whose wiring gives `due` a duration —
  `days(n)`, `weeks(n)`, the juxtaposed `2 days`, a bound parameter in either (`days(:inbound_reminder)`), or the
  action's own `due:` default when the wiring omits `due` — now previews the **date** `as_of` + the duration, where it
  used to refuse with `cause: TtrpEmitException`. `as_of`'s date is taken in the world's zone: new setting
  `automation.worldZones` / `AUTOMATION_WORLD_ZONES`, comma-separated `world=Region/City` pairs (`demo=Europe/Prague`);
  an unmapped world is UTC; a fixed offset (`+01:00`, `GMT+1`, a fixed-rule region such as `Etc/GMT+1`) or an unknown zone fails at start. A `working_days` due
  needs the calendar, and no recipe declares that read yet: it is refused by name — `501 preview-unsupported`,
  `detail.cause: "working-days-due-needs-calendar"`, `expression: "due"` — even on an empty or unselected route.
  S2.9b computes it. Undeclared `due` (wiring evidence) and every non-duration date expression are unchanged.

- **Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.22.7 → 0.22.9; translator/plan-proto 0.14.3 → 0.14.4
  (MW S4.2b, ✅D-MW-99; absorbs AU S2.7).** ttr-core 0.22.9 (Collite/ttr-core#426): the YAML schemas are no longer
  preloaded, so a `yaml` load no longer holds ~240 MB of schema validators for the life of the process (16 MB retained
  after a canonical demo-cs load, measured in ttr-core); a dialect file over 6 000 000 code points is refused at read
  with `ys/profile-invalid` "Canonical document <file> exceeds 6000000 code points" and the source loads the rest; the
  typed `er2db_entity` mapping carries its `whereFilter`; an explicit `er2db_attribute` with a bare column anchors
  under a standalone entity's table. Translator 0.14.4 (Collite/ttr-core#424) types a CASE/UNION of ragged string
  literals as VARCHAR. grammar 0.22.9 was built on translator 0.14.4, so both lines move together: one translator line
  across metadata, resolver, automation and translate.

- **automation 0.11.44 — `preview-unsupported` names the wiring and logs its cause (ttr-server#443).**
  A dry run's `501 preview-unsupported` from an action expression, a condition, a native writer, obligation or
  obligation transition mapping, or the obligation snapshot now carries `detail: { wiring, action, kind, expression?,
  cause }` — the wiring's key (`#<position>:<routes>-><action>`), `kind` (`expression` · `condition` · `mapping` ·
  `snapshot`; a snapshot names no wiring), the expression's declared argument name (`when` for a condition) and the
  cause: the compiler diagnostic id (`TTRP-EXP-001`, `TTRP-FN-001` …), the check's name (`comparison-kinds`,
  `non-finite`, `writer-mapping`, `obligation-mapping`, `obligation-transition`, `obligation-snapshot` …) or the
  exception class (`SQLException` …). The message is unchanged; generated SQL and bound values are still never shown.
  The failed run stores the same detail in its `error` (`GET /automation/runs/{id}`) and its protocol gains one
  `automation` entry `{ event: "failed", status: "failed", error }`; every other failure stays code-only, as before. One
  WARN line per refusal (`org.tatrman.automation.apply.PreviewRefusals`) names the run id and the wiring and carries the
  cause's message with bound values, dates derived from them, and route values of three characters or more replaced by
  `?` (a bound value under three characters only where it stands alone). No migration; nothing that was supported
  changes.

- **automation 0.11.43 — an answer run decides the answered key's held rows at Open (D-159 completed; ttr-server#429).**
  A verified engine answer (`engine.taskId` + `answeredBy`, from the engine client) no longer re-runs the recipe and
  holds the approved key again: it finds the instance's run that held the key (waiting, or closed: a decided key replays
  `200`), commits that key's held group (D-99 first; no `role.ops`), records `{ decision, by, at, answer }` on the rows
  and closes at Open — a run of the new kind `answer`
  (migration V14), `201 { status: "closed", answer: {…} }`. Its `evaluate`, part reads and `close` are
  `409 close-not-ready · answer-run`; unmatched answers are the new `409 answer-unmatched`; `engine.decision` other than
  `approve` is `400 engine · decision-unsupported`; a bare-scalar `port.key` is `400 port · key-not-object`, and `port.key` is matched verbatim (`no-held-key` lists the held keys). Run status
  gains `kind`, `answer`, `actions[].decided` and `batch.held`. V14 only widens the `kind` check and adds two indexes;
  Flyway's default ignores it as a future migration on a rollback below 0.11.43, whose service then reads `answer` runs
  as closed runs and runs an answer Open as an ordinary run again (the pre-S3.5 behaviour).

- **Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.22.3 → 0.22.7; translator/plan-proto stay 0.14.3 (MW S4.1).**
  Load diagnostics in metadata's `/health` and in refresh warnings now report 1-based columns: the same file shows a
  column one higher than before (`x.ttrm:12:5` where 0.22.3 showed `x.ttrm:12:4`; `:0:0` still means "no position").
  metadata, resolver and automation resolve a single translator line (0.14.3; on 0.22.3 automation and resolver took
  0.14.1 transitively). The `yaml` source kind and `MetadataLoader.of` arrive in the reader. `grounding-lexicon`'s next
  server-libs POM names ttr-lexicon/ttr-snapshot 0.22.7. The three readers' fat jars are built with Zip64 (✅D-MW-86).

- **golem-py: the LLM lane calls the gateway over HTTP; the CLI loads the operator library
  (OL W1c·S3a, D-43).**
  - Gateway 2.0 is REST-only, so the lane's client now sends one non-streaming
    `POST {GOLEM_LLM_TARGET}/chat/completions`: system and user messages, `temperature: 0`,
    `response_format: json_object`, and the team key as `Authorization: Bearer`. It no longer
    calls `llm.v1 CreateResponse` (nothing served it), and golem-py no longer generates
    `llm.v1` stubs. The shared `proto-llm` module is unchanged.
  - **Migration:** `GOLEM_LLM_TARGET` is now an HTTP(S) base URL ending in `/v1` (bp-dsk:
    `http://llm-gateway.ttr-server.svc.cluster.local:7280/v1`), not `host:port`. The new
    `GOLEM_LLM_API_KEY` carries the team's `ttrk-` key from a Secret; it is required when the
    lane is on and never printed. `GOLEM_LLM_MODEL_CLASS` defaults to `smart`, sent as
    `model_tags` (the gateway's catalog has no `capable` tag), and an explicit `GOLEM_LLM_MODEL`
    is sent instead. The ladder rung keeps the name `capable`.
  - A target that is not such a URL, or a key with characters no HTTP header can carry, exits
    2 when the gateway client is built. The error names the wrong part and at most the
    `scheme://host:port`, never the value. With the lane switched off the target is not read.
  - Failures:
    - No answer, a timeout or a non-2xx status refuses `LANE_UNAVAILABLE`. The refusal
      carries only the status and the gateway's error code, else its type
      (`HTTP 401 invalid_api_key`, `HTTP 400 invalid_request_error`).
    - A 2xx reply with no completion text, or one cut off (`finish_reason` `length` or
      `content_filter`), refuses `QUERY_NOT_WRITTEN`.
    - The whole call is bounded by the `capable` rung's timeout, with no client retry.
  - `GOLEM_LEXICON_ARCHIVE_PATHS` (`os.pathsep`-separated, estate first) loads the operator
    library from the estate's lexicon archive, such as bp-dsk's `hartland-lexicon` ConfigMap.
    An archive that cannot be read, has no operator library or holds a malformed one exits 2.
    With none configured, questions naming an operator still refuse `NO_CAPABLE_PLUGIN`.
- **golem-py: the CLI takes the LLM lane's settings, and four lane-on conversations join the
  conformance tier (OL W1c·S3).**
  - `src/main.py` builds the door, the gateway and the model slice from `GOLEM_*`. Before
    the turn, a lane that is on is checked for a world, a slice, the `capable` clock and the
    prompt file (`check_lane_config`); a bad configuration exits 2.
  - `--json` prints the answer's envelope: SQL, provenance, rows, `llm_handled`. A refusal
    or an ask prints without its lattice.
  - The image sets no `GOLEM_*` default of its own (they live in `GolemSettings`). Five
    variables name the estate; without `GOLEM_QUERY_TARGET` or `GOLEM_LLM_TARGET` it answers as
    before. A missing or invalid ladder file, or an unknown profile, also exits 2.
  - The member-literal check traces a string literal by where it sits (review-343
    ✅R343-A): in `WHERE`/`HAVING`/`ON`/`QUALIFY` at any depth, between `WHEN` and `THEN`, in a
    sub-query's select list or a `VALUES` list, or compared to any non-literal operand
    (`UPPER(col) = 'X'`). Dates are exempt by name: typed and temporal-cast literals, ISO
    dates, a date function's arguments, and period labels compared to a date function
    (`TO_CHAR(d,'YYYYMM') = '202610'`). Before, only a few comparison shapes were traced, and
    concatenation, literal-only operands, other operators or a sub-query could carry an
    invented member past the check. Nesting deeper than 64 parentheses refuses `invalid_sql`.
  - Conversations: `conformance/conversations/` gains a `lane:` block (recorded slice,
    gateway replies, door outcomes, reference date) and four fixtures: `ol-lane-covered`,
    `ol-lane-relative-period`, `ol-lane-door-repair` and `ol-lane-query-not-written`. The
    five heroes still run with the lane off, unchanged.
- **`ttr-nlp` and `nlp` — pipeline stages through the `ttrnlp.stages` group (OL W1b·S1).** New
  module `ttrnlp.stages`: the `Stage` protocol, `StageTrace`, `installed_stages()`. The loader, `validate_sources`,
  the `ttr-nlp validate` CLI and the `nlp` runner reach stages through the group only; the rule engine is
  registered there by this wheel (`rules = "ttrnlp.rules.stage:RulesStage"`). `LoadedState.stages` and
  `.stage_status` are new; `LoadedState.packs` / `Gathered.packs` are read-only views of the `rules` stage until
  the rule engine moves out; `loader.PACK_SUFFIX` is gone (`ttrnlp.rules.stage.PACK_SUFFIX`). New code
  **`NLS-PACK-006`**: a pipeline naming a stage that is not installed (ERROR, fail-all), or a typed source file
  no installed stage owns (INFO, not read). `nlp` pipelines take `stages: [{stage: <name>, …}]`; `rules:` stays
  as an alias. Two entries naming one stage are a boot error. No proto change; rule behaviour unchanged.

- **automation 0.11.41 — the route invariant tolerates CHAR padding and records `route_padded` (ttr-server#428).**
  Evaluation accepts trailing plain spaces only when the trimmed route or detail-route stamp matches its route port.
  Other whitespace and detail context stamps remain strict. One non-refusing warning
  per padded port, including its row count, is persisted in the decision, surfaced in run status and logged at WARN.
  Both durable and session status carry the warnings; decision readers ignore future additive fields.
  Genuine mismatches and the other decision invariants still fail; older decisions default to no warnings.
  Rolling back below 0.11.41 breaks run status for decisions that recorded a warning.

- **golem-py — the LLM lane at `emit` (OL W1c·S2).** With `GOLEM_LLM_LANE_ENABLED` (default on), a gateway
  and a door configured, a question that composed and carries no blocking gap is answered by one `llm.v1`
  call that writes a `SELECT` over the model slice's `er.*` entities (prompt: `config/llm-lane-prompt.md`).
  Before the door, the code checks a strict JSON object, one `SELECT`, slice names only, no parameters, a
  member literal (compared to a column, or in its `IN` list) found as whole words in the lattice, and
  `handled_spans` naming carried gaps. The door runs it under the caller's subject; one rejection buys one
  repair. Each call counts against `max_llm_invocations`. New refusal reasons `QUERY_NOT_WRITTEN` (budget,
  second rejection, invalid object, broken rule) and `LANE_UNAVAILABLE` (meta.v1, llm.v1 or query.v1
  unreachable). The answer envelope gains `sql`, `llm_handled` and `provenance.lane` / `llm_model` /
  `sql_sha256`; `gaps_carried` is unchanged. With the lane off, answers are exactly as before.
  `golem_py.lane.check_lane_config` fails a lane that is on at startup when the `capable` rung has no
  timeout or the prompt file does not parse.
- **translate · validate · chrono · geo · money · metadata — translator/plan-proto 0.14.1 → 0.14.3 (ttr-core#407).** A
  parameter the SQL author CASTs (e.g. `CAST(:p AS VARCHAR)` inside `||`) now survives Query's SQL → ER → REL_NODE → DB
  re-entry. A REL_NODE decode failure keeps the code `rel_node_schema_resolution_failed`, and its text now names the
  failing plan node (the exception class goes only to translate's WARN log). From 0.14.2: T-SQL `[name]` identifiers are
  rewritten to quoted identifiers before parsing, schema detection and saved-query reference extraction. That rewrite also
  catches `ARRAY[…]` and `c[1]` (ttr-core#412). The published `translate-snapshot` and `server-proto` POMs now name 0.14.3.

- **`server-libs` — the grounding kernel published (OL W3·S1).** `org.tatrman:grounding-core` (plan.v1
  recipe scaffolding: `PlanExpr`, `SqlRenderer`) and `org.tatrman:grounding-lexicon` (the `ground:<kind>`
  trigger slice: `GroundingSlice`, `GroundingSliceSource`) join the set, which is now sixteen libraries. Same
  coordinates, POM metadata and sources/javadoc jars as the rest; no code or API change. `grounding-core` depends
  on `server-proto` and `text`. `grounding-lexicon` depends on `text` and on ttr-core's `ttr-lexicon` and
  `ttr-snapshot` at the grammar ref.

- **golem-py — the LLM lane's three clients (OL W1c·S1).** The `llm.v1` gateway client (`CreateResponse`:
  a JSON object at temperature 0, model class `capable`, the caller's timeout), the `meta.v1` model slice
  (`GetModel` for `GOLEM_META_PACKAGES`; the bound refs' ER entities first, capped at
  `GOLEM_LLM_MODEL_SLICE_ENTITIES`, default 40; its entity names are the ER read allow-list) and the SQL door
  (`query.v1 Run`: SQL over `ER`, the caller's subject, the allow-list as `allowed_er_reads` — sent even when
  empty; Arrow IPC rows, `top_n_applied` truncation, ERROR batches as `DoorRejected`, a gRPC failure as lane
  unavailable). New settings `GOLEM_QUERY_*`, `GOLEM_LLM_*`, `GOLEM_META_*`; the new `Deps` ports default to
  `None`, so nothing answers differently yet. `plan.v1` and `translator.proto` now come from the
  `ttr-plan-proto==0.14.1` wheel, `pyarrow==24.0.0` is a dependency, and the Python floor is 3.13.

- **chrono · resolver · grounding-mcp — the `scan` capability (OL W1a·S1).** `grounding.v1` gains no field: the
  comment on `GetStatusResponse.capabilities` names the key `scan`, and `"true"` means the service implements
  `Scan` (OL-C1). chrono declares it. The resolver reads the grounder's `GetStatus` (kept for
  `RESOLVER_GROUNDING_STATUS_TTL_SECONDS`, default 60) and calls `Scan` only while the key is there; without it the
  turn writes no `scan_failed` and logs nothing per turn, and `Ground` is unchanged. `grounding-mcp`'s `scan_time`
  stays listed and answers the tool error `not_available` against a chrono without the key
  (`GROUNDING_STATUS_TTL_SECONDS`). Roll chrono before, or with, the resolver and `grounding-mcp`: a reader that
  meets an older chrono scans nothing until its next status read (OL-C5).

- **llm-gateway — DX-P4 extraction route and Azure prices.** `extract-strong` now aliases the existing
  Azure chat row (catalog name `gpt-4.1`; the reference deployments point it at `gpt-5-mini`), preserving
  strict JSON-schema forwarding. Sol, gpt-5-mini, text-embedding-3-small and the new Terra row carry Azure
  list input/output prices (DX-D22); Terra is an Azure reasoning model without tier aliases or tags.
  Tag routing (`model_tags`) breaks ties by price, so the new prices move `complex` to gpt-6.1-sol and
  `balanced`/`default`+`tatrman` to gpt-4.1 (from gpt-4o / claude-sonnet-4-6). Other rows retain their flagged
  interim prices. No key or governance changes.

- **resolver — chrono finds time spans.** One `Scan` call adds DATE entities before the existing
  universal path, retaining original NER DATE/numeric/MONEY ownership, quoted literals, request context
  and separate time phrases for interpretation. Any overlap drops the whole Scan candidate; numeric
  years retain #206's contextual, anchor-required promotion. The local time-phrase regex is removed. Scan failures keep NER
  spans and record `scan_failed`; `values` grounding keeps its interval without a column attribution.
  Replay coverage includes the Czech reserve question, adjacent spans and UTF-16/code-point mapping.

- **metadata — ops review corrections.** Accepted non-fallback filesystem content can confirm CN promotions;
  Git confirmation remains restricted to the configured default branch. Successful no-change refreshes avoid
  repeated CN database observations, and failed observations retry. HTTP `read-timeout-ms` now sets a deadline for the
  entire response, including a slow body; a blocked read can overrun by one further read-timeout
  (worst case 2 × `read-timeout-ms`), and DNS resolution is unbounded (R202-D). Archive errors keep their
  diagnostics outside that deadline. Internal-source refresh replies reflect accepted results while
  preserving content reports; invalid unknown source ids and refs are not echoed. Configured keyed ids
  retain their spelling and remain refreshable. CN observation completes on every outcome, including errors.
  CN chart guards now fail explicitly, and the certification command verifies the precise branch-policy
  refusal, forces the RPC refresh and refuses optimized Python execution.

- Add a repeatable isolated bp-dsk metadata ops certification command for published image digests.

- **metadata — authored relation names and CN chart configuration.** `RelationDetail.name` (additive field 10)
  now accompanies the existing endpoints/cardinality/join pairs in GetModel, GetObject and GetSnapshot.
  Standalone `cn.*` / umbrella `metadata.cn.*` configure the existing candidate store with optional DB/PR
  Secret refs; defaults stay off and existing extraEnv/secretEnv entries take precedence by env name.
  Report/form/layout/md read paths and shapes remain unchanged. Czech keyword stop words are verified
  in the pinned runtime jar and local image archive; no dependency or resource copy is introduced.

- **metadata — default tag closure and entity vocabulary.** Additive `ResolveTags` returns the exact tagged
  object closure, package cover and nonblocking requirement warnings; strict requests refuse incomplete scopes.
  `GET /model/vocabulary?tags=` exposes scoped authored entity/attribute aliases and index/fuzzy hints from the
  served snapshot. No legacy agent registry or configurable closure policy is imported. Existing reads are unchanged.

- **metadata — declared sources and conditional HTTP reads.** `metadata.sources` now accepts an explicit
  git/filesystem/http source list as well as the existing env-backed keyed slots. A list replaces the default
  source object. HTTP sources GET a bounded, safe tar.gz tree using per-source bearer credentials and ETags;
  304 reuses the cached tree through strict validation. Failures retain accepted content while independent
  sources can advance. Source versions/types remain visible over HTTP/gRPC; HTTP has no write/promotion path.

- **metadata — gated branch refresh and serving reports.** HTTP `/refresh?branch=` and RPC `RefreshRequest.branch`
  can select a branch or full commit SHA with `METADATA_ALLOW_NON_DEFAULT_BRANCH=true` (default false).
  Explicit configured-default requests remain allowed. Refused loads retain the accepted model and restore the
  prior ref/checkout locally. Status/refresh responses add serving, last-attempt/last-success and retained-content
  reports; HTTP status and RPC GetStatus add kind counts and tags. Git SHA is exposed as `commit`; existing composite
  `model_version` remains unchanged. All proto changes are additive; ordinary no-branch refresh remains supported.
  Status reads remain responsive during refreshes and share captured counts/tags. Deleted remote branches fail
  visibly while retaining accepted content; malformed refs are refused before loading. Preview content cannot
  confirm a pending CN promotion, and vocabulary-only refreshes preserve content reports.

- **metadata · resolver · query · automation — grammar 0.21.1: `variant` is read as `subkind` (ttr-core#349).** A
  cn model may write `def variant X { of: … }`. The loader reads it as the `subkind` stereotype, so the cn candidate
  store, the lexicon and every cn lint treat it exactly as `def subkind X`. A 0.21.0 reader refuses `variant` as a
  parse error, so these services roll before any served model uses the word. 0.21.1 also packages ttr-core#347's
  canonical YAML schemas in `ttr-parser` (`/schemas/*.json`); nothing here reads them yet. Pin: `tatrman-grammar` /
  `tatrman-ttr-metadata` 0.21.0 → 0.21.1; translator/plan-proto stay 0.13.0 (their sources are unchanged).

- **llm-gateway — a budget refusal no longer takes a rate-limit slot, and `Retry-After` holds when the window is
  over-full.** A request the key's rate limit admits and the money-budget pre-check then refuses (`insufficient_quota`)
  gives its slot back, so a key retrying over its budget no longer fills its rate window with requests that never went
  upstream. When the window holds more requests than the limit (the limit was lowered, or replicas briefly read
  different team limits), `Retry-After` is the time until enough of them leave to bring the count under the limit. It
  was the time until the oldest one left, often 1 s, and a caller that obeyed it stayed refused until the surplus aged
  out. A key refused again and again is logged once (INFO, on each replica) until it is next admitted;
  `llm_gateway_ratelimit_refused_total` still counts every refusal.
- **`ttr-nlp` — one text holding the MorphoDiTa batch break token no longer unbatches the rest.** `BatchLemmatize` on
  MorphoDiTa now sends a text that contains `ttrnlpbatchbreak` in a request of its own and the other texts as one
  batch, with the results in request order. Before, one such text sent every text of the request one by one: a caller
  sending batches of 64 under a 10 s deadline made 64 backend requests instead of 2, and when they ran past the
  deadline the whole batch failed. A batch reply that does not split back into its texts still falls back to one
  request per text of that batch.

- **metadata — forms are served verbatim, as `<name>.form.json` or `<name>.yaml` (SM D-11).** `GET /model/forms` now
  answers `{ forms: [{ name, source, sha, form }] }`: `form` is the authored document unchanged; `name` (the path stem,
  nested directories kept), `source` and `sha` (the served commit of the form's Git source) sit beside it. Before, the authored fields were spread at the top level and
  `target` was overwritten with the path stem, so a row-entry form lost its `target: { entity, lowering }`. Forms may
  now be `forms/<name>.form.json` as well as `forms/<name>.yaml` (JSON goes through the same YAML 1.2 loader and
  limits). One name authored in both is served by neither, and a `.json`/`.yml` file under `forms/` that is not a
  form is reported in `/status.issues` instead of being skipped silently. The only reader so far, the Studio BFF's
  presence probe, counts the list and is unaffected.

- **llm-gateway — a key's rate limit is a true 60 s window, and a request the rate limit refuses no longer counts.** The
  limit (`rateLimit.requestsPerMinute`, min-wins with the key's override) now admits at most that many requests in any
  60 s ending now: a sliding log per key in Redis (`llm-gateway:rlw:{keyId}`, a sorted set), where only admitted
  requests are recorded. It was two minute buckets — the current minute's count plus the whole previous minute's, every
  request counted — so a steady caller was held to about half its limit, and one retrying through its refusals stayed
  refused. `Retry-After` is now the time until the oldest admitted request leaves the window. A refusal is logged (INFO,
  the key id) and counted (`llm_gateway_ratelimit_refused_total`). The old `llm-gateway:rl:*` buckets expire on their
  own within 120 s.

- **metadata — startup requires a configured content source.** With none, startup logs
  `no_model_source_configured` and exits non-zero, including with `METADATA_STRICT_SWAP=false`.
  A blank git branch now counts as unconfigured, like a blank URI; an explicit fallback can still serve.
  A configured source with unavailable or empty content still starts unready and retries.
- **resolver · metadata — grammar 0.20.2 (ttr-core#337).** `definition.render:v1` renders a same-row
  participant read through a held foreign key again (`exists Paired involving this.pair`, where the row holds the
  key). On 0.20.1 every such read refused with "the row named holds another key". Composite keys pair by name, so a
  relation that lists its join pairs in another order is not crossed. `cn/phase-bounds-participant` now counts
  participants: a phase whose `from:` / `until:` event has two participants the bearer can be is refused, and the
  message names both. Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.20.1 → 0.20.2; translator/plan-proto stay
  0.13.0.

- **resolver — BREAKING: an assertion frame names its `concept` (grammar 0.20.1, translator 0.13.0; ttr-core#315,
  #331).** `assertion.validate:v1`, `assertion.lower:v1` and `assertion.explain:v1` read
  `org.tatrman.assertion.v1.Assertion` field 1 as `concept` (was `event`). The binary encoding is unchanged, but the
  doors parse JSON strictly with no alias, so a call that still sends `{"assertion": {"event": …}}` is
  `INVALID_ARGUMENT`. The field takes events, validity rows, phase episodes and subkinds. Grammar 0.20 also refuses a
  durative event (`cn/durative-event`: a kind with a lifetime or a phase instead), and its Czech explain reads a
  phase's definition with «dokud». Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.18.16 → 0.20.1;
  translator/plan-proto 0.12.11 → 0.13.0.

- **automation — install the preview runtime in Application.** Authenticated Open/evaluate/close and staged
  output routes now use the configured Query door, storage, queue workers and ledger clock. Shutdown fences
  execution and joins workers/sessions before closing dependencies after HTTP drain. The chart requires
  exactly one replica with Recreate updates because original contexts and credentials stay in one process;
  after restart, durable evidence remains readable and missing execution contexts refuse.

- **query — parameter refusal and Compile isolation (#260).** `Run` now maps translate's
  `parameter_unknown` to `parameter_unbound`, preserving its message and position. Other translation
  refusals remain `translator_rejected`. SQL with no bindings still parses verbatim until ttr-core#334
  and a translator update; Compile preserves translator codes. Compile derives required parameters
  from its returned plan (first-reference order, no unused declarations), using this caller's values
  and caller/translation types only. Parameter bindings are no longer cached, preventing cross-caller
  value disclosure. Execution binding names match the worker exactly (`id`, not `{id}`); optional
  omissions require explicit NULL. Logical saved queries cannot declare parameters (LQ-5).

- **automation — isolate obligation placement warm-up failures (#335).** Unexpected placement failures
  no longer refuse the entire refreshed bundle. Cache each world’s original failure, warn once, and report
  it only when a fulfilment Open needs that placement, before claiming the run. Insert-only recipes remain
  available. Placement reads the pinned model rather than an independently copied entity list.

- **automation — compiler-derived obligation read scope.** Adopt internal grammar/metadata 0.18.16
  (translator/proto stay 0.12.11) and share Core's native-obligation lookup predicate across preparation,
  Open and preview. The regenerated fulfilment fixture reads orders without an artificial obligation JOIN;
  the compiler declares the separate lookup scope. Its changed SQL/text evidence is deliberately re-approved,
  while the superseded approval refuses before any claim. Candidate/key selection and durable fulfilment
  are checked through evaluate, retry, close and restart. Physical writes and live certification remain pending.

- Automation previews support governed calendar counts in action expressions and wiring conditions.
  Open pins declared ER scope, compiler-resolved calendar storage and an explicit door route before claim.
  Evaluation journals one complete guarded snapshot and executes the published compiler graph in DuckDB;
  security-narrowed or capped reads refuse without batch/action completion. Bound-date-minus-column
  expressions (including derived bounds) use the same public calendar lowering; numeric subtraction stays
  numeric. Calendar-key action inputs, column date shifts and absolute working-day deadlines remain
  unsupported. Runtime dependencies use 0.18.16; the calendar producer fixtures remain on 0.18.14.

- Automation fulfilment previews use a bounded v2 lookup of selected entity/kind/canonical-key identities,
  refuse security-narrowed obligation snapshots even with restricted decision views enabled, and reject
  missing obligation read scope before claiming a run. Placement outcomes are cached per bundle/world;
  insert and fulfil use the same stdlib schema check. Stored obligation keys must use canonical text.


- **automation — declared-package world validation.** Adopt the internal 0.18.14 toolchain and pass
  complete loader packages to the compiler's resolver at Open. Obligation placement uses the actual pinned
  world, replacing the temporary host-list projection. Unknown/partial hosts and missing package scope
  refuse before a run or idempotency key is claimed. No calendar reads or physical writes are added.

- **automation — open obligation insert previews.** Native obligation actions with explicit text kind,
  date due and complete target keys propose deterministic open rows from pinned metadata and Open time.
  Key/date assignments validate on empty selections, large/composite keys remain exact, and equal
  proposals share one row. Conflicting due dates refuse atomically. No extra reads or physical writes;
  physical existing-open checks, signals and calendar evaluation remain pending.

- **automation — governed obligation fulfilment previews.** Native obligation transitions resolve exact
  business keys/kinds through one journalled scoped snapshot, using the pinned world's compiler-resolved
  logical storage and run identity. Missing/ambiguous matches and opposing transitions refuse atomically;
  equal effects share a row, self transitions stay silent. Query scope/restriction/ceiling checks precede
  snapshot use. No physical write, signal, general indirect lookup or calendar execution is enabled.

- **query — opt-in world requirement on multi-world doors (#261).** When `QUERY_REQUIRE_WORLD`
  is on (default **off**) and `QUERY_WORLDS` names more than one world, `Run` and `RunSavedQuery`
  refuse omission with `world_unspecified` before
  compilation/cache lookup or saved-query metadata lookup. The existing world fields and mapping
  from #264 are reused; flag-off and zero/one-world omission preserve derived/default routing. Explicit
  known-world routing, unknown-world refusal and world-independent Compile are unchanged. Caller roles
  do not select a connection. Enable only after callers migrate; do not enable on doors routing tables
  outside their worlds by `world.table-connections` patterns: naming a world overrides those patterns,
  and omission is refused ([#344](https://github.com/Collite/ttr-server/issues/344)).
  `/status` reports `require_world`. query-mcp accepts optional `world`; catalog column probes are cached
  per world and role set. The Python client classifies `world_unspecified` as `OperationalError`.

- **metadata — strict source publication and gRPC source health (#258).** `METADATA_STRICT_SWAP`
  defaults to true: the library strict report (ERRORs and dropped files), exceptions and empty
  model content refuse a source. Culprits retain their previous contribution; a clean second pass
  publishes independent changes. Unattributable or persistent errors refuse the transaction, charging
  only changed configured sources. Strict startup publishes nothing until a configured source is accepted. Rejected versions remain retryable, including
  the same SHA. All refresh entry points share the guarded path. `/status.strict_swap`, source
  failures and file issues expose the policy and refusals. `GetStatus.sources` now reports accepted
  source versions, timestamps and health. Set the switch to false for legacy partial publication.


- **metadata — md catalog structure and physical bindings (#274).** The JSON index, graph and object
  routes now include loaded md objects, dimension membership, cubelet grain/measures and hierarchy
  levels. Logical-to-physical er2db/md2db edges use the existing `MAPS_TO` type. Graph scopes omit
  edges with excluded or unresolved endpoints. Valid typed binding endpoints take precedence over
  definition-graph fallbacks. Er2db copies compare resolved endpoints, ignoring differences in descriptions,
  tags or `whereFilter`; identical pairs serve once. Conflicting copies are omitted until ttr-core#321.
  Md2db/md copies compare rendered definition, imports, package, parent and compatible effective provenance.
  Directive-less db/er declarations use the loader's kind defaults. Ambiguous identities and er2db,
  md2db-domain/map objects with multiple or contested targets are omitted. Multi-source cubelets retain every
  source table; a conflicting binding id does not suppress their other sources.
  Md attributes retain localized labels, source paths match db/er paths, and hierarchy nodes expose
  ordered `levels`.
  Colliding md ids retain the library-selected declaration; warnings name kept/dropped file:line and parent.
  Identical md precedence copies produce no collision warning.
  Empty hierarchy levels are omitted. The complete projection and outgoing-edge index are cached
  after package publication, including startup priming under the registry swap monitor. Viewer rendering
  remains a separate change.

- **metadata/fuzzy/resolver — compiled lexicon HTTP channel (#273).** `GET /model/lexicon.tar.zst`
  serves exact Git-commit archive bytes with SHA-plus-blob ETags and conditional 304 responses.
  Multiple configured Git sources require `?source=`; readers can opt into an ordered HTTP URL list.
  The resolver polls in the background (default 30 s); resolve/gate requests never fetch HTTP archives.
  Existing mounted
  ConfigMap paths remain the default. Archive read errors appear on `/status` without blocking the
  live model, and never expose old bytes under a new SHA. HTTP readers retain existing validation and
  last-good semantics, bound download size and total time, and retry outages. Same-SHA read repairs
  wait for the next registry swap. No deployment or default channel switch.

- **connect-openmetadata 0.1.4 — clickable Studio model links.** Add native
  `ttrStudioLink` hyperlinks to projected tables, ER/MD terms and metrics while
  retaining the existing `ttrUrl` string and foreign metadata. Both links use one
  validated Studio origin. Concepts stay in OM; with Studio configured, remove
  both link keys from planned CN terms. After deprecations, normalize Approved and Draft
  out-of-plan owned terms: ER/MD get both model links; CN/other prefixes get neither.
  Terms in every other status retain their links, including retired `/viewer?qname=` links from
  0.1.2 or earlier: editing metadata re-runs OM approval and can un-deprecate them.
  Dotted glossary names use quoted FQNs in lookups, term creation and RDF import.
  0.1.4+ reads state written by later versions, ignoring unknown fields.
  Dry-run discloses the additional normalization on stderr; stdout stays JSON-lines. Metric and table links
  outside the current export (both keys) are not migrated (follow-up #325). Without Studio, existing
  links remain unchanged. The version fingerprint forces a real projection on
  upgrade from 0.1.3; equivalent resolved workspaces share the cache identity.
  State now saves the export world; rollback to 0.1.3 or earlier needs a fresh state path.

- **connect-openmetadata 0.1.3 — Studio model links.** Replace unsupported `/viewer?qname=…`
  links with `/m/<workspace>/s/db|er|md`. `--studio-workspace` defaults to the export
  world and can name a different manifest project. Concepts stay in OM; sync with
  a Studio origin removes their obsolete Studio URL while preserving other custom
  properties. Links open whole models; exact-object navigation and new-CN diagram
  support remain follow-ups. Upgrade forces full projection through the options fingerprint.

- **metadata — report and form template reads (#272).** Cluster-internal `GET /model/reports`,
  `/model/report?id=`, and `/model/forms` serve authored templates from configured Git sources at the
  served source SHA. Report detail includes the original YAML, base64 workbook and SHA-256 checksum;
  unknown ids return 404. Content swaps with the model, and invalid YAML/missing workbooks appear in
  `/status.issues`. Template I/O failures retain the source's last successful catalog (or an empty first
  catalog) and report the stale SHA without failing the live model. YAML parsing matches the consumer's
  YAML 1.2 Core settings, with a 100-level nesting limit and stable binary/set projections. Unchanged
  successful SHAs and identical template read failures reuse their encoded catalogs; invalid configured
  roots and symlinked template folders/ancestors are diagnosed without following them. The routes are
  read-only; rendering remains with the report consumer.

- **automation — preview review repairs.** Nested context/candidate references fail closed pending
  callee pinning, action-level `due` defaults match explicit durations, and nested literals retain their
  original escapes. Invalid would-text placeholders identify the template. Fixture verification rejects
  extra files in both check and restore modes. Explicit undeclared `due` accepts durations/NULL and
  `on_due` accepts calls/NULL; all three wiring properties stay outside writer assignments while declared
  columns remain assignments. Role scope is required and prepared values retain their pinned action.
  The same kind rules apply recursively to nested `due`/`on_due`, checked once during preparation.
  Until callee types are pinned, a nested declared `due` column wired with a date also refuses.
  Fixture restore requires its README and reports restored blobs.
  Action-level `on_due` default application remains an explicit P3 obligation.

- **automation — partial action and relative duration preview.** Full H3 can preview its proposal and
  buyer ask. Action-typed calls retain supplied arguments as `deferred: true` intent; `due` preserves exact
  `amount`/`unit` evidence, including pinned working-day counts. No nested dispatch, grouped task creation
  or absolute/calendar deadline is performed. Invalid values refuse atomically even on empty routes.

- **Umbrella metadata release cohort:** pin metadata and its in-repo consumers to
  `0.11.30`, including health, charon and opt-in automation. The server and regenerated
  clients use `MetadataService` together; a pre-rename consumer image cannot call it.
  Other images retain their existing tags. The disposable kind gate verifies an
  anonymous metadata image pull and the published service's gRPC status call.

- **metadata — the model-graph service is renamed from `veles` (MR).**
  `services/metadata`, package `org.tatrman.metadata` (including `cn` and `export`),
  gRPC `org.tatrman.meta.v1.MetadataService`, charts `metadata` and `meta-mcp`, and
  image `ghcr.io/collite/metadata` replace their previous names. Rebuild JVM consumers
  for the moved `org.tatrman.metadata.client` API and regenerated gRPC stubs.
  Environment variables use `METADATA_*`, `META_MCP_SERVER_PORT` and
  `OTEL_ENABLED_METADATA` / `OTEL_ENABLED_META_MCP`; configuration keys use
  `metadata.*` / `upstream.metadata.*` (including automation's `door.metadataUrl`
  and `bundle.metadataSource`). This is a hard cut, with no legacy aliases.
  Source-load metrics change from `veles_model_source_load_failures_total` /
  `veles_model_source_loaded` to `metadata_model_source_load_failures_total` /
  `metadata_model_source_loaded`; update dashboards accordingly. The meta-mcp telemetry /
  OTel service name changes from `veles-mcp` to `meta-mcp`; the metadata chart’s default
  OTel service name changes from `veles` to `metadata`. Query retry logs use the
  operation label `metadata.get_query` instead of `veles.get_query`. The health
  status-adapter key changes from `veles` to `metadata` (roster `adapter = metadata`);
  update the health image and roster together. Ports 7260/7261/7262, proto package and message
  layouts, database schema, CN routes, and `METADATA_GIT_*` stay unchanged.
  **One-wave rollout per cluster:** the server and all consumers in ttr-server, kantheon
  and tatrman-platform (studio-bff) must roll together; the previous gRPC service path is removed (MR-2).
  No release is cut by this PR; publishing belongs to MW-P0.2.

- **resolver — the er statement lane places; it does not re-decide (grammar 0.18.12, ttr-core#308).** The er lane
  now refuses whatever md's validator refuses, and for the same reasons. It also refuses a phase whose join would fan
  out the event's rows, and a negated phase that needs a join. A negated phase reads `NOT COALESCE((…), FALSE)`. A
  member value must match its key's type (`cn/slot-mismatch`). `latest` is capped at the evaluation day, a period
  instant is read on its day through the calendar, and an instant compares as an interval. A refusal reports md's
  finding with "— and on E-R: …" appended. The door's JSON shape is unchanged. Pin: `tatrman-grammar` /
  `tatrman-ttr-metadata` 0.18.11 → 0.18.12; translator/plan-proto stay 0.12.11.
- **automation — `concat` in writer defaults.** Grammar 0.18.11's two-operand,
  NULL-strict `concat` is accepted in native writer-default and argument expressions (e.g. a `YYYY-Qn` label from
  `:as_of`). Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.18.10 → 0.18.11; translator/plan-proto stay 0.12.11.

- **resolver — the er statement lane on `statement.lower:v1` (CN-P6 ⚑S62-1, A-CN-101).** Grammar 0.18.10's
  `ttr-concept` reads a statement on E-R when md carries no single read of it. The door's JSON now carries `lane`
  (`md` | `er`), and for an er read `erSql` — SQL over entities, every placeholder bound, which the query door runs as
  it is (`source_schema: er`) — with no `plan`; `refused` is true only when neither lane reads the statement. The
  advisory `cn/lowered-on-er` names md's reason. Pin: `tatrman-grammar` / `tatrman-ttr-metadata` 0.18.9 → 0.18.10.
- **connect-openmetadata 0.1.2 — complete sync and cache identity.** Skipped scanned
  tables/columns or mapping omissions retain the old state for retry. Summaries add
  `not_modified` to distinguish 304 from a real sync. State fingerprints mapping
  options plus connector/current OM versions; legacy state forces a full sync.
  Rollback to 0.1.1 requires a fresh state path.

- **connect-openmetadata 0.1.1 — Hartland catalog integration.** Optional
  `locators.openmetadata.schema` maps a model schema handle to the scanner's physical
  schema without changing model identities or ownership filters. HTTP 304 syncs print
  a zero-counter summary while retaining state and making no OM calls.
  Optional `--cn-name-mode qname` supports concept kinds/qualities with equal labels
  under OM's case-insensitive glossary-wide name constraint; existing label mode remains default.

- **connect-openmetadata 0.1.0 — live OM 2.0.6 conformance and image.** Adds a PostgreSQL/OpenSearch lane,
  real fixture scanning, RDF/search probes and CI image smoke. Default CN path is glossary after live RDF
  hierarchy/language loss. Corrects tableColumn custom-property registration and explicit column tag reads;
  uses stable qname catalog names for ER attributes/MD terms. Native metric parent-table assets plus
  registered ttrColumnAssets retain exact column FQNs (OM drops native column references). The image runs
  as the pinned ingestion base's openmetadata user. OpenSearch pin is 3.4.0.

- **llm-gateway — `deep` is the smart tier** (gpt-6.1-sol). The generic `deep` tier — what Golem composes the query
  on, and its ladder's `capable` rungs — moves from the `gpt-4.1` row (`azure-gpt-41`) onto `gpt-6.1-sol`
  (`azure-gpt-61-sol`, alias `smart`, ttr-server#297). `mini` and `fast` stay on the chat deployment
  (`AZURE_OPENAI_CHAT_DEPLOYMENT`); `AZURE_OPENAI_SMART_DEPLOYMENT` moves `deep` with `smart`.

### Added — XM P2 OpenMetadata writer (S2.2)

- Add `check` and `sync`: ensure string custom properties and Tatrman tags, import
  CN OWL with glossary fallback, upsert terms and native metrics, and attach
  properties, tags and asset links to scanned tables/columns.
- Reconcile by stored TTR qname (imported CN terms by IRI), preserve established
  IRIs and catalog metadata, and deprecate missing objects without deleting them.
  Unchanged repeat syncs perform no writes; dry runs and 304s do not advance state.
- Surface failed SDK patches and partial HTTP 200 import/link failures, retry 5xx
  responses with bounded backoff, and atomically save state only after success.
  Live OpenMetadata conformance remains the following Stage's gate.

### Added — XM P2 OpenMetadata connector (S2.1)

- Add the installable `ttr-connect-openmetadata` Python planner: read consistent
  world exports from a directory or HTTP, retain ETag state, and print deterministic
  glossary, metric, property, tag, asset-link and deprecation operations as JSON lines.
- Pin OpenMetadata ingestion 2.0.6 (PyPI 2.0.6.0), record inspected SDK/endpoint facts,
  and add an isolated Python CI gate. The S2.1 planner performs no OpenMetadata writes.

### Added — XM P1 external metadata export

- Extend `/model/export` with shared graph/definitions/Turtle/XMI projections, model/package/area scopes,
  bounded snapshot deltas, conditional requests and explicit lossiness/errors; retain legacy TTR and DOT routes.
- Publish full parsed definitions and captured connection/rename sidecars on initial load and refresh.
  CLI/HTTP parity tests compare bytes using the invented XM world and the same pinned grammar bundle.
- Pin the grammar/metadata API closure and parity CLI to internal bundle 0.18.8; Veles is rebuilt because registry and source snapshot JVM APIs changed.

### Other changes

- **resolver — an unbound mention may bind a value label** (md/hop HP-H). The lookup rung asks a G1 mention across
  categories in the `MODEL_OBJECT`, `OPERATOR` and now `MEMBER` classes. A `MEMBER` row is an authored word for one
  member (a value label or value alias); a data value carries no class, so lex-matcher still never offers one to a
  mention. Before, a value label under a measure could bind by no path: „Tržby z tržiště v roce 2025“ left `tržiště`
  unbound (a measure governs no value, and the rung asked for objects only), and the answer summed every channel.
  Now `tržiště` binds `er.entity.sales.channel#marketplace`, FILTER.
- **resolver — a value label binds as a member a door can render** (md/hop HP-H). A declared row whose class is
  `MEMBER` on an er attribute (a `valueLabels` entry; the archive spells it `er.entity.<e>.<a>.<code>`) is now read in
  the lattice's member spelling, `er.entity.<e>.<a>#<code>` — the ref every data member already has — by every place
  it leaves the matcher (one rule, `DeclaredMembers`):
  - the lattice binding, and a value's attribution to `er.entity.<e>.<a>`;
  - the resolution's domain binding (`target_ref`, `entity_type_ref` = the attribute) and a clarification option's
    `target_ref`, so a picked label resumes as the member;
  - the re-gate: a member-spelled hypothesis is also looked up under the label's archive category, and a hypothesis in
    the archive spelling confirms the member spelling.

  Before, the five-segment ref reached the query door as the attribute with nothing to compare to, so a question
  restricted by a value label („tržby z tržiště“ once the channel words are labels of `sales.channel`) could not take
  the fast path. `md.` members keep their spelling; an empty code or a ref already spelled as a member is left as it is.
- **veles — the cn candidate store and promotion** (CN-P5 S5.3, cn contracts §6). Producers submit candidate concepts,
  terms and relations as `cn-candidate.v1` (ttr-concept 0.18.3, `org.tatrman.concept.candidate`); a steward rejects or
  promotes them; a promotion is a model-text pull request, and the candidate is `promoted` once a model load carries
  its def. **Off by default:** on only with both a database (`METADATA_CN_DB_*`) and a token issuer
  (`METADATA_CN_AUTH_ISSUER`, `METADATA_CN_AUTH_JWKS_URI`); off, every route below answers `503 CN_STORE_OFF` and Veles
  serves the model as before.
  - REST on the HTTP port: `POST /v1/cn/candidates` (201 new; 200 for a proposal already stored, which returns the
    first candidate with `"duplicate": true`) · `GET /v1/cn/candidates?status=&producer=&stereotype=&sort=newest|evidence&limit=`
    · `GET /v1/cn/candidates/{id}` (with its audit `history`) · `POST /v1/cn/candidates/{id}/reject` `{"note"?}` ·
    `POST /v1/cn/candidates/{id}/promote`. JSON out wraps the document: `{"candidate", "state", "content_hash",
    "submitted_by", "submitted_at", "updated_at", "promotion"?}`. `state` adds `pending_merge` (a promotion opened, not
    merged yet) to the document's three statuses; the document stays `proposed` meanwhile.
  - Every call needs a verified bearer token (RS256 against the realm's JWKS). The caller is the token, never a field:
    `submit` takes a producer the registry admits **and** the caller may speak for (`METADATA_CN_PRODUCERS`,
    `producer=principal[|…]`, a principal being a service account's client id or `user:<username>` for a person;
    `manual:<p>` only by the steward `p`); `reject` / `promote` need the `cn-steward` realm
    role (`METADATA_CN_STEWARD_ROLE`). `import:*` is always refused.
  - Promotion reads the promotion source (`METADATA_CN_PROMOTION_SOURCE`, default the git source) through a checkout of
    its own, writes the patch, and gates it: the model before and after the patch, through the strict load report and
    the cn definition diagnostics. A new error refuses it (`422 CN_PROMOTION_GATE`); other new findings ride in the pull
    request, and a phase's pull request carries its er rendering. The diff and pull-request text are kept and served
    by the API; the diff's paths are the repository's (the source's sub-path included), so `git apply` takes it at the
    repository root. A GitHub pull request opens when `METADATA_CN_PR_TOKEN` is set (REST Git Data API, branched from
    the gated base commit); `METADATA_CN_INBOX_DIR` also writes `<id>.diff` / `<id>.md`. `canon_ref` = the promotion
    source's commit at the load that first carries the def, `:`, the def's qname.
  - `POST /v1/vocabularies/{id}/version` `{"version", "bundle"?}` (the `cn-importer` role) · `GET /v1/vocabularies[/{id}/version]`:
    registered versions are published in the model's `cn.vocabularyVersions` (ttr-server#281 item 1).
  - `METADATA_CN_NOTIFY_URL`: every candidate event is POSTed there, fire and forget (the steward app's queue seam).
  - The store: tables in schema `metadata` of the configured database, migrated by Flyway on first use; a database
    that is down costs the candidate API until it is back, never Veles's start.
  - The grammar bundle pin moves to 0.18.3 (`tatrman-grammar`, `tatrman-ttr-metadata`).

- **resolver — the four cn door families** (CN-P5 S5.1, cn contracts §4). The resolver's MCP server, beside
  `resolve.bind:v1` and behind the same fail-closed OBO gate, now answers `statement.validate:v1` · `statement.lower:v1` ·
  `statement.explain:v1` · `assertion.validate:v1` · `assertion.lower:v1` · `assertion.explain:v1` ·
  `concept.search:v1` · `definition.render:v1`.
  - Each frame tool wraps one of ttr-concept's pure functions (`org.tatrman:ttr-concept`, grammar bundle 0.18.2). A frame
    arrives as protobuf JSON (`org.tatrman.statement.v1.Statement`, `org.tatrman.assertion.v1.Assertion`) and an
    unknown field is an argument error. A frame the module refuses is a result, `refused: true` with its `cn/*`
    findings, never a guess; `isError` is for bad arguments, a missing model, or a resume token that does not verify.
  - `concept.search:v1` reads the vocabulary: one lex-matcher lookup, the resolution order, the lift. It returns
    concepts only, each with its stereotype, `via` and every source.
  - The model comes from `RESOLVER_CONCEPT_MODEL_PATH` (`resolver.concept.model-path`): the estate's model tree, or a
    snapshot archive of it. It is served only when its content id is the one the lexicon archive names
    (`modelSnapshotHash`); otherwise the frame tools answer `CN_MODEL_SKEW`. Unset, they answer `CN_MODEL_UNAVAILABLE`.
    Every answer names the snapshot it was read from.
  - A resume token inside a frame (`Candidate.resume_token`, `MemberRef.resume_token`) is checked with the resolver's
    codec: signature, age, the caller it was issued to, and that it offered what the slot names (`RG-RES-002`). The
    doors never mint one.
  - The resolver image now carries `ttr-concept` and, through it, `ttr-translator` (Calcite). A build guard,
    `verifyNoDbClient`, keeps any database driver or ADBC client off its runtime classpath: the doors never write.

- **lex-matcher + resolver — the declared layer reads lexicon archive v6** (CN-P4). The grammar bundle pin moves to
  0.18.1, whose `ttr-lexicon` reads `ttr-lexicon-compiled/v6`: concept entries under `cn.*` refs, the reverse index
  (`liftsTo`) on er and md elements, and the default sense on rows. lex-matcher serves a concept's terms as declared
  vocabulary under the concept's ref, as it serves an er object's. `fuzzy.match:v1` and Lookup keep their shape, and
  narrowing a match to a concept's ref works. A v5 archive still loads, with the schema-version WARN. When two archives
  carry the same ref, the merged layer now keeps its concept facts (`stereotype`, `erTarget`, `via`, `ofRef`) and the
  union of its `liftsTo`; before, it dropped them. **Rollout:** these readers ship before any estate rebuilds its
  archive as v6.
- **resolver — concepts resolve, lift and gate** (CN-P4). On an estate with a `model cn`:
  - A term that names a concept binds the concept. Its values gate as the concept's ER landing's would: "Praha"
    under "zákazníci po splatnosti" is the customer address's city.
  - An element or member hit lifts to the concepts grounded on it: its own ref, a member's attribute and that
    attribute's entity. A lift never crosses a relation or lands on a phase.
  - A span with several readings follows the cn resolution order. A phase yields to its bearer, then the default
    sense, then `sense_priority`. A concept and an element it grounds to bind the concept; one it does not ground to
    is asked about, concepts first.
  - `resolver.v1.EntityBinding` gains `concepts[]` (`ConceptReading`: `concept_qname`, `stereotype`, `via`,
    `lift_provenance[]`, `note`). This is additive; `resolve.bind:v1` JSON carries it as `concepts`.
  - A concept binding's `domain` names the concept's ER landing, never the `cn.*` ref. So does a clarification
    option that offers a concept (`object_kind` `concept`), and picking it binds the concept reading. A concept with
    no landing carries the advisory note `cn/ungrounded` or `md/er-unmapped`; its values resolve as open values.

  An estate without a `model cn` resolves exactly as before.
- **query — the stated layer is part of the compiled-plan cache key** (review-123 R3). The cache keyed a plan by
  model version, text, language and parameter signature. The detector decides the layer with `source_schema`, so one
  text stated DB and then ER was served the first caller's plan. The key now includes `source_schema`.
- **query — a statement over `obj.query` and `db.dbo` states no layer** (review-123 R9). The edge stated ER for any
  `obj.…` name. A saved query can read either layer, and the door picks the layer its body reads, so stating ER
  refused a DB-lane saved query joined to a table as mixed. The door now decides.
- **query chart — the receipts password Secret is optional** (review-123 R4). A missing `passwordSecret` held the
  query container in `CreateContainerConfigError` and took the whole door down, although receipts are best effort.
  Now the service starts, logs `Flight edge: receipts off (no QUERY_RECEIPTS_DB_PASSWORD …)` at WARN, and runs every
  statement without a receipt. A receipts host with an empty password now means receipts off.
- **query — the Flight SQL edge reads a quoted dotted schema as its two parts** (#275). The catalog lists each schema
  as one name (`er.entity`, `db.dbo`, `obj.query`), so a JDBC tool that writes SQL from it quotes the name:
  `SELECT t.* FROM "er.entity".warehouse t` (DataGrip, IntelliJ, DBeaver opening a table). The door read `"er.entity"`
  as one identifier and refused it (`translator_rejected: Object 'er.entity' not found`). The edge now unfolds it, at
  the head of a name or after the connection's own catalog: `"er.entity"` becomes `er."entity"`. The text keeps its
  length, so a refusal's position (`x-ttr-line` / `x-ttr-column`) still points into the client's text, and the
  namespace stays quoted (a reserved word such as `db."user"` still parses). A quoted name the statement defines itself
  (`AS "db.w"`) is left alone. The edge's tokenizer also treats `//` as a comment, as the door's parser does, and treats
  a comment between a name's parts as whitespace, so the world check sees `hartland_us/* */.er.entity.x`. A new spec
  runs the edge's text through the translator itself and checks the object each name resolves to.
- **`ghcr.io/collite/superset` — the operated Superset image** (BI-3, C-18): official Superset 6.1.0 + `psycopg2-binary`,
  `authlib` and `ttr-sqlalchemy` 0.11.0, all pinned; no configuration baked in. Tag-only lane
  `superset/v<superset version>-ttr<N>` (`superset/v6.1.0-ttr1` → `superset:6.1.0-ttr1`). `images/superset/README.md`.
  Since then (review-123 R12–R15): the base is pinned by digest, and what the three packages pull in is held to
  Superset's own pins, so a rebuild resolves the same set (identical to `6.1.0-ttr1`'s, so no new tag). CI builds
  the image on any change to it. The release refuses a `superset` version that is not `<x.y.z>-ttr<N>`.
  `compose/superset/` now builds on this image rather than repeating its install (`SUPERSET_IMAGE` build arg; a wheel
  in `wheels/` still replaces `ttr-sqlalchemy`; the `TTR_SQLALCHEMY` build arg is gone).
- **query — the Flight SQL edge states the layer a statement names** (BI-0 memo S-8, found live on the first deploy).
  The edge sent statements with `source_schema` unset, and the door's detector resolves bare table names only, so
  `SELECT … FROM db.dbo.warehouse` (or `er.entity.warehouse`) was refused `detection_failed` ("warehouse exist in
  multiple schemas (db, er)") on any model whose entities share names with its tables. Now `er.…` / `obj.…` names
  state ER, `db.…` names state DB, and a statement naming both `er` and `db` states ER (refused as mixed: see
  `docs/jdbc.md` for which code). The stated layer is the statement's, so its bare names are read in it too
  (`db.dbo.inventory i JOIN warehouse w` reads the table). Only a statement with no qualified name stays unstated. The
  schema probe for a logical query's columns goes the same way.
- **`ttr-sqlalchemy` — a new PyPI wheel: a DB-API driver and the `tatrman://` SQLAlchemy dialect** (BI-2) over the
  Flight SQL edge, for Superset, pandas and anything that takes a SQLAlchemy URL. Python ≥ 3.10, SQLAlchemy 1.4 or
  2.x, pyarrow ≥ 16; no gRPC stubs (it speaks Flight SQL through `pyarrow.flight`). Tag lane
  `python-sqlalchemy/v<x.y.z>[-RELEASE]`. Guide: `shared/libs/python/ttr-sqlalchemy/README.md`.
  - `tatrman://<host>[:<port>]/<world>?tls=…`: one URL = one world; `connect_args` `token`, or `user` / `password`
    (exchanged for a bearer at connect).
  - Introspection from the edge's catalog only: schemas `er.entity` · `obj.query` · `db.dbo`, entities and bound tables
    as tables, saved queries as views, Arrow-typed columns, primary keys, foreign keys from relations with join pairs.
    Every identifier quoted; a dotted schema as two names (`"er"."entity"."warehouse"`). Each relation is its own
    foreign key: two relations to one table are two keys.
  - `:name` parameters are written in as literals (the edge takes no bound parameters); a name with no value is
    refused `parameter_unbound` before anything is sent.
  - A result is read whole before its first row, so a stream the edge fails on its receipt (`world_mismatch`) yields
    no rows. The cursor carries the closing metadata: `correlation_id`, `connection_id`, `top_n_applied`, `notices`.
  - Refusals keep the edge's code and sentence (`err.code`, `err.message`) under the PEP 249 classes.
  - **Superset's engine spec** (`superset.db_engine_specs: tatrman`, tested on Superset 6.1.0). A Tatrman database
    reads as its viewer: the viewer's token comes from Superset's per-database OAuth2
    (`DATABASE_OAUTH2_CLIENTS["tatrman"]`, Keycloak's authorization code; `issuer` derives the endpoints). A database
    with impersonation off, or with no client to get a token from, refuses to connect (`BI_REQUIRE_IMPERSONATION =
    False` lifts that, for a local trial). An answer the door's row cap cut is refused as a `RESULT_TOO_LARGE_ERROR`
    warning naming the cap. Time grains are day, month, quarter and year, with no week yet.
    Every alias is quoted; refusals map to Superset's DB-API errors with the edge's code and sentence.
    `docs/superset.md` is rewritten to match; `compose/superset/` runs it locally (not a production topology).
- **query — an Arrow Flight SQL edge for BI tools** (BI-1). Opt-in, port 7308 (`QUERY_FLIGHT_ENABLED`), for the stock
  Flight SQL JDBC driver (DBeaver, IntelliJ), ADBC and the `tatrman://` dialect. Every statement is the door's own
  `Run` with the caller's verified identity. Client guide: `docs/jdbc.md`; operator's: `docs/operations.md` § BI.
  - **Identity:** a realm bearer (verified as query-mcp verifies one), or a user name and password the edge exchanges
    for one (Keycloak's direct-access grant, client `jdbc`). No anonymous mode; an enabled edge needs
    `QUERY_FLIGHT_AUTH_ISSUER`.
  - **Worlds:** `RunRequest.world` / `RunSavedQueryRequest.world` (field 8, additive) pick the connection through
    `QUERY_WORLDS` (`world=connection_id,…`); an unknown world is refused `unknown_world`. The edge reads the world
    from the `world` property (or the JDBC `catalog`), and refuses a statement naming another catalog
    (`world_mismatch`).
  - **Row ask:** every statement asks for as many rows as its caller's ceiling allows (`row_window.limit`
    2147483647), so it gets `VALIDATE_MAX_TOP_N` or its role's higher value; its own `LIMIT` lowers that.
  - **Catalog:** packages come from every kind it lists (entities, queries, tables, views), so a package of only
    saved queries is listed. A saved query's probed columns are kept per model version and role set, probed four at
    a time. Foreign keys carry a name per relation (`fk_key_name`). A catalog qualifier is recognised with every part
    quoted (`"hartland_us"."er"."entity"."warehouse"`).
  - **Results:** the closing metadata's `notices` carry the warnings of every batch (a worker's `blob_too_large` on
    the batch it concerns), once each; an answer with no rows still has its columns; a client that stops reading for
    5 minutes is ended `TIMED_OUT` (`client_stalled`).
  - **Receipts:** one `bi_receipts` row per statement (schema `query`, created on first use; best effort), read with
    `GET /receipts` by `query-platform-admin`. A receipt keeps the statement's notices (`notices` jsonb, the closing
    metadata's list), from migration V2.
  - **Lifecycle:** an enabled edge that cannot listen fails the service's start, and `/ready` is not ready while it
    is not running. An unread statement waits `pending-ttl-seconds` from its `FlightInfo` (not from its start).
  - **Chart:** `query.flight.*`, `query.worlds`, and the `tatrman-service` library's `ports.extra` (default renders
    unchanged). The edge is single-replica: the chart refuses `flight.enabled` with `replicaCount` above 1.
- **The door's small contract drift, fixed** (BI-1, C-10/C-11):
  - **query — `parameter_unbound` is emitted.** `Run` (and so `RunSavedQuery`) refuses a parameter the plan reads
    with no value, before dispatch; it used to bind NULL and answer zero rows. An explicit NULL (`is_null`) is a
    value. `Compile` still reports such a parameter in `required_parameters`. The proto now says the SQL spelling is
    `{name}`.
  - **workers — `ExecutionOptions.row_limit` is exact** (Postgres, MSSQL, Polars). It was checked per batch, so a
    limit below the batch size let the whole batch through.
  - **workers — an empty result names its columns** (Postgres, MSSQL): the tail of a stream that sent no data batch
    carries a zero-row batch of the statement's schema in `arrow_ipc`, as Polars already sent one. After data
    batches the tail stays empty.
  - **validate — `VALIDATE_MAX_TOP_N_BY_ROLE`** (`role:rows,…`) raises the row ceiling for callers holding a role;
    the default stays everyone's. A role name may contain `:` (the rows follow the last one). A malformed entry fails
    the start.
  - **wire — `ResultBatch.notices`** (field 9, `Notice{code, requested, applied}`): query puts `top_n_applied` there as
    well as in `messages` when the cap cut the answer. `requested` is 0 when the caller stated no number: no row
    window, or the largest one.
  - **translate — readable refusals.** Every refusal is one line without Calcite's exception class, position prose
    or repeats (`Object 'warehouse' not found within 'er' — did you mean: …`); the position moves to
    **`ResponseMessage.line` / `column`** (fields 5/6, additive), which query keeps on `translator_rejected`. "Did
    you mean: ?" with nothing to suggest is gone.

- **translate — a bare `JOIN` that stays a Cartesian product is refused** (#232, part 2). On `ttr-translator` /
  `ttr-plan-proto` **0.12.6**, translate sets its `refuseUnconditionedBareJoins` on `ParseToRelNode`, `Translate` and
  `Explain`. (0.12.5 must not be run with the option: it turned a WHERE filter reading both sides of an FK-only bare
  join into the join's whole condition, dropping the foreign key; ttr-core#223.)
  - A SQL `JOIN` with no `ON` that the model cannot condition fails with `join_unconditioned`. That covers a join with
    no relation, more than one relation, or one whose relation declares no join pairs, when no table foreign key
    completes it either. The message names the sides: `a JOIN without ON that the model cannot condition: no relation
    or foreign key joins entity.date_dim and entity.item; write the ON`.
  - It is decided per join where the physical stage runs. With a `DB` target, that is the call itself. On query's two
    calls, the ER half answers its plan with the join marked (`JoinNode.condition_required`), and the DB re-entry
    refuses it. validate's ER pass keeps the mark through a row policy or a mask.
  - **The switch:** `translate.refuse-unconditioned-bare-joins` (env `TRANSLATE_REFUSE_UNCONDITIONED_BARE_JOINS`),
    default `true`. `false` is the behaviour before: the join runs, with its `JOIN_NO_RELATION` warning.
  - **Explain** shows the refusal the parse gives, where it showed the Cartesian plan the parse refuses.
  - query answers it as `translator_rejected` with that text. query-mcp `compile` answers it with the code itself.
  - **Not refused:**
    - the comma list and `CROSS JOIN`, the author's own Cartesian products, which keep their `JOIN_NO_RELATION`
      warning;
    - a bare join a table FK conditions;
    - a bare INNER join its `WHERE` conditions: a top-level comparison between its two sides (`=`, `<`, `>`, …; not
      `<>`, not an `OR`). Its plan is the one the switch off gives, so an FK-only relation keeps its foreign key;
    - a plan with no mark, such as `RunSavedQuery`'s stored plan.
  - veles parses saved queries with the translator's default and is unchanged; its own join check stands.
  - **validate — a mask no longer gives a join with no condition an empty one.** The mask rewrite set every join's
    condition, so a Cartesian product or a marked bare join came back from validate's ER pass with an empty condition,
    which the DB re-entry cannot decode: with any MASK rule such a statement failed `rel_node_schema_resolution_failed`
    (an FK-only bare join, which the re-entry would have conditioned, included).
  - **Deploy: restart query after translate rolls out.** query's compiled-plan cache keys carry no translator
    version, so for up to an hour (its expire-after-write) a cached plan from the previous translate keeps running:
    a bare join it ran unrefused still runs.

- **translate, query, query-mcp** — a join the model cannot condition is no longer silent (#232). The translator leaves
  it a Cartesian product with a warning, and translate used to answer a successful parse with the plan alone.
  - **translate**: `ParseToRelNode` and `Translate` now carry the translator's join warnings in `messages`, in its own
    code and text: `JOIN_NO_RELATION`, `JOIN_AMBIGUOUS_RELATIONS` and `JOIN_KEY_NAME_COLLISION` at WARNING,
    `JOIN_RELATION_WITHOUT_PAIRS` (a join left to its foreign key, which conditions it) at INFO.
  - **query**: the WARNINGs on the plan that runs reach the caller, from the DB parse (on the ER path, the DB re-entry).
    `Run` puts them on `context.warnings` (`source_service = "translate"`, `source_stage = "expand_joins"`), and
    `Compile` puts them in `messages`. A cached plan keeps them, so a cache hit says what the miss said. The INFO is not
    passed on: that join was conditioned, and on a model whose relations declare no join pairs it would be said of
    every join.
  - **query-mcp `query` reads `pipelineWarnings` from every batch it collected**, each warning once, where it read the
    last batch alone. The notes a hop makes on the stream ride its first batch: query's compile, cache and join
    notes, dispatch's, and the worker's unsupported-type warnings. So an answer of more than one batch lost them all,
    and an answer cut at `row_limit`, the likely shape of a Cartesian product, has no last batch to read.
  - **query-mcp `compile`** puts the parse's join WARNINGs in `messages` (`severity: "warn"`) beside `ok: true`, where
    it used to answer `messages: []`.

- **query** — a SQL text that reads a saved query by name (`obj.…`) is no longer cached. Translate inlines the read
  query's stored plan as it parses (since the run-time fill-in), so the cached plan froze the body as of that model,
  and the cache key's model version (often unset by callers) does not move with a model swap: a changed, FAILED or
  removed read query kept being served until an operator refresh or the TTL. Such a text is recompiled every run, like
  an expanded logical body. `RunSavedQuery`'s stored plan is keyed by its own bytes and stays cached.

- **query — `RunSavedQuery`** (new RPC, LQ-T7·S2, L-31): run a saved query by name, from the plan veles stored when it
  parsed it. The request is `RunSavedQueryRequest` (`qualified_name`, `context`, `execution_options`, `bypass_cache`,
  `row_window`). There is no re-parse of the query's text, and a query it reads is already inlined.
  - The stored plan joins `Run` as a `REL_NODE` source in its own lane. A logical query (`er.query.<name>`) takes the
    ER half: Validate pass 1, MAP_TO_PHYSICAL, then Validate pass 2. A db query takes the DB half. The caller's roles,
    row policies and row window apply exactly as for `Run`, and `context.parameters` bind declared parameters by
    name (`parameter_unbound` from Query before dispatch otherwise; the guard was added in #264).
  - Refusals come as an error batch: `saved_query_not_found`, `saved_query_pending`, `saved_query_parse_failed`, and
    `saved_query_unavailable` when no metadata service is reachable.
  - Entitlement is Validate's alone for now. Nothing calls it yet; it is for automation agents and workflows.
  - query now reads veles' `GetQuery` for it: `veles.host` / `veles.port` (`VELES_GRPC_HOST` / `VELES_GRPC_PORT`,
    default `veles:7261`, the in-cluster service name).

- **metadata (veles), translate, query** — pins `ttr-translator` / `ttr-plan-proto` **0.12.4** (LQ-T6, L-30): a logical
  query read by another one is a temporary entity whose relations follow its columns. `FROM obj.query.spend_per_shopper
  r JOIN shopper`, where the query passes `sale.shopper_id` through as its `GROUP BY` key, is conditioned through the
  relation `sale → shopper` it inherits, FK-only relations included; veles stores it PARSED where it refused it
  (`logical_query_join_unresolved: JOIN_NO_RELATION … a derived table`). A query that passes no attribute through
  inherits nothing and is refused as before. An FK-only join to an entity stacked on a `GROUP BY` query is conditioned
  too (ttr-core#204). Every other join is decided exactly as on 0.12.3.

- **metadata (veles) — the grammar bundle 0.16.0** (`ttr-parser` … `ttr-metadata`, `ttr-snapshot`, `ttr-lexicon`). A
  model may now carry TTR-M 0.16: `model automation` files, the automation members of a `def world` (`def identity`,
  `def grant`, `def deployment`, `def process`), `writable:` on a world storage and `states:` / `transitions:` on an
  attribute. Veles loads them instead of refusing the file; the automation objects are the `automation` tier of the
  snapshot (not yet served over gRPC). A malformed grant or deployment is dropped with a load error
  (`ttr/automation-grant-dropped`, `ttr/automation-deployment-dropped`). A model without automation files loads as
  before.
- **translate** — at run time a saved query can read another one (LQ, L-28). The handle translate parses with now
  serves every PARSED saved query under its obj name (`obj.query.<name>` for a logical or `model query` query,
  `obj.<schema>.<name>` for a db query), with its stored plan as the body, as veles' worker does during its
  dependency-ordered parse. A query's text sent through `query.Run` (a Golem pattern, the lattice, free SQL) that
  reads another saved query therefore parses, with the body inlined from the stored plan: validate sees the tables
  and entities it really reads, so row policies and masks apply. Before, it failed `Object '<name>' not found within
  'obj.<namespace>'`. A FAILED or PENDING query has no stored plan in the snapshot and is not served; text that names
  no saved query parses byte-identically. Schema detection leaves `obj.*` references out of its verdict (the stated
  schema stands; tables and entities beside them still vote); it reported each one `schema_object_unknown`, and
  `query.Run` refused the text before the parse. `/status`'s `saved_query_count` now counts the queries served under
  `obj.query`; it was always 0.
- **metadata (veles)** — a saved query with a string literal outside Latin-1 (`'Poštovné'`, a `TRANSLATE` over `čšž`)
  parses again. Since the dependency-ordered parse, the worker's first Calcite use in the process was
  `Translator.savedQueryReferences`, which on 0.12.1 (unlike the parse entry points) did not promote Calcite's literal
  charset to UTF-8 before Calcite freezes it, so Calcite stayed on ISO-8859-1 and every such body was FAILED: `Failed to
  encode … in character set 'ISO-8859-1'`, or a validation error naming none of it (`Cannot apply 'CHAR_LENGTH' to
  arguments of type 'CHAR_LENGTH(<UNKNOWN>)'`, when the typed-placeholder retry hit the literal). Pins `ttr-translator`
  / `ttr-plan-proto` **0.12.3**, whose `savedQueryReferences` promotes the charset first, and the worker promotes it
  itself before anything else; a refresh or a restart did not help, as every start ran the same order.

- **metadata (veles)** — a logical query whose bare `JOIN` the model cannot condition is refused:
  `logical_query_join_unresolved`, carrying the translator's joiner text (`JOIN_NO_RELATION`,
  `JOIN_AMBIGUOUS_RELATIONS`, `JOIN_KEY_NAME_COLLISION`). The translator leaves such a join unconditioned and warns;
  the worker stored the plan anyway, so an entity stacked on the query answered every reader with the Cartesian
  product, and nobody was told. An FK-only relation (`JOIN_RELATION_WITHOUT_PAIRS`, INFO) is conditioned from its
  foreign key at MAP_TO_PHYSICAL, so a logical query's body is also taken to the physical level once at parse time:
  one foreign key between the tables parses; two (`JOIN_AMBIGUOUS_RELATIONS` there) are refused the same way. A db
  query is not checked: its joins are its author's SQL (a comma join conditioned in WHERE, a deliberate CROSS JOIN),
  which model joins do not touch. Found by the independent review of the logical-queries adoption.

### metadata / query / validate — logical queries: saved queries over entities, entities stacked on them

A saved query declared in a `model er` file is a **logical query** (`er.query.<name>`): written over entities —
entity and attribute names, a bare `JOIN` conditioned from the relations — and usable through an entity stacked on it
(`binding: { target: { query: er.query.<name> } }`), whose attributes bind the query's output columns. Pins
`ttr-translator` / `ttr-plan-proto` **0.12.0** and the grammar bundle (`ttr-metadata`, …) **0.15.2**, where the
lane, the strict parse and the expansion live.

- **metadata (`veles`) — each saved query parses in the lane it is declared in.** A logical query is stored at the
  ER level (entity scans kept, bare joins conditioned); every other query in the db lane, as before. Both parse
  strictly, so a body that reads the other lane, or both, fails by name: `lane_mismatch` (a db query reading
  entities), `mixed_lanes` (entities and tables in one body), `logical_query_parameters` (a logical query takes
  no parameters). The codes land in `GetQuery` / `ListQueries`' `parse_error_message`. The worker reads the
  model through the query path's own adapter (`SnapshotModelHandle` over the model's snapshot), so a query parses
  against what the translate service sees. A db-lane query that parsed before stores the same plan. Two failures
  read differently: a body naming an unknown table is `lane_mismatch: … neither entities nor tables: <name>` (with
  a did-you-mean) where it was `validation_failed: … Object '<name>' not found`, and a saved query that reads no
  table at all (`select 1`) is refused (`lane_mismatch`) where it parsed.
- **metadata — an entity stacked on a query is checked against the query's output.** Each attribute's bound column
  (or its own name, when unbound) must be an output column of the stored body; one that is not is reported by
  `GetStatus` as a WARNING `entity_query_output_mismatch` naming the entity, the attribute, the column and the
  body's columns. The query itself stays PARSED.
- **metadata — `GetSnapshot` and `GetObject` serve relations with their detail** (`RelationDetail`: the entities and
  the `join:` pairs); they were descriptor-only. The translator conditions a bare entity `JOIN` from these, so a
  join onto a stacked entity — which has no foreign key, only `join:` pairs — is conditioned. A relation bound to
  a foreign key carries no pairs and its joins are conditioned from the key as before; an estate whose relations
  declare `join:` pairs now has its bare joins conditioned from them at the ER level.
- **metadata — the `GetSnapshot` ETag names the serving process** (`<version>.q<n>.<epoch>`): a restarted server
  settles on the same version and generation, and a consumer holding the previous process's snapshot was told
  "not modified". The ETag stays opaque.
- **translate — `ParseRequest.expand_logical_bodies = 6`, `TranslateRequest.expand_logical_bodies = 8`** (wire,
  additive). Set on a `target_schema = ER` parse, the ER half expands every entity stacked on a logical query in
  place: a boundary Project stamped `expanded_from = <entity>` over the query's body. A no-op for a DB target.
- **translate — a TransDSL `query_ref` to a logical query is refused** (`query_ref_logical_query`): a logical
  query is read through the entity stacked on it, and its ER-level plan has no physical form on that path.
- **query — the ER half of the two-pass path asks for the expansion** (`Run`, `Compile`). The DB re-entry closes
  the boundary itself: the physical plan is the one the unexpanded path produces. An ER plan carrying an expanded
  body is not cached — the body would freeze in it, while unexpanded every run's re-entry reads it from the live
  model — so a query over a stacked entity recompiles on every run. The one-pass DB path and query-mcp's `compile`
  are unchanged.
- **validate — pass 1 secures a stacked entity and the entities its body reads.** A policy keyed on
  `er.entity.<x>` matches a scan of `x` and a boundary stamped `expanded_from = x`; its Filter goes directly above
  the matched node, and a node is wrapped once (an entity read inside a body and at top level is two nodes). The
  receipt (`security_applied`) names the policy's own key — the stacked entity for a boundary match.
  `used_objects` lists the stacked entity beside the entities its body reads. The mixed-layer check is unchanged:
  an expanded body is pure ER.
- **validate — column rules (DENY / MASK) keep the ground they had before the expansion.** A stacked entity's
  boundary stands where its scan stood — its attributes are the columns it exposes — and the logical query's body
  under it is neither read nor rewritten by them: a MASK on a stacked attribute masks the consumers above the
  boundary (so a row policy placed above it still filters on the real value), and a rule on an entity the body
  reads does not reach through the stacked entity.

### metadata — a saved query can read another saved query (`obj.<namespace>.<name>`)

A SQL body names another saved query as `obj.<namespace>.<name>`: `er.query.x` (a logical query) and `query.x` (a
`model query` file) are `obj.query.x`, a db query `db.<schema>.x` is `obj.<schema>.x`. Pins `ttr-translator` /
`ttr-plan-proto` **0.12.1** (the reader's row type comes from the referenced query's stored plan; references are
extracted before parsing; a referenced body with parameters is refused) and the grammar bundle (`ttr-metadata`, …)
**0.15.4** (a `def query` in a `model db` file loads as a db query instead of `ttr/wrong-file-kind`, and so do a
`drill_map` there and an `er2cnc_role` in a `model cnc` file; `def area` and the `def project` header are legal
beside any `model` directive).

- **metadata (`veles`) — saved queries parse in dependency order.** A query parses after every saved query it reads,
  against a handle that serves their stored plans; the reader's stored plan has those bodies inlined, so nothing at
  run time looks a saved query up. The lane is decided after inlining, as before: a logical query may read a logical
  one; reading a db query is `lane_mismatch`. Refused, each naming what it read: `saved_query_unknown`,
  `saved_query_ambiguous` (two saved queries share the obj name — e.g. a logical and a `model query` query of one
  name), `query_reference_cycle` (with the path), `saved_query_failed` (with the referenced query's failure) and
  `saved_query_parameters`. A model whose bodies read no saved query parses exactly as before, in one pass.
- **`translate-snapshot`** — `SnapshotModelHandle.from(snapshot, savedQueriesAsObj = false)`: with `true`, every
  parsed saved query is also served under its obj name (a name two queries share under neither). Only the metadata
  worker sets it; the translate service keeps the default, so a saved query is never run by name (LQ-6).

### resolver + lex-matcher — several declared lexicon archives, loaded as one layer (#209)

An estate whose packages come from two sources (Veles' `METADATA_GIT2_*`) got a lexicon for only one of them: both
services read ONE compiled archive, so the second source's words bound nothing. A word every reading of which lies in
another area's package then looked exactly like an unknown word, and an agent asked the user what it meant instead of
refusing it as another area's question.

- **A list of archives.** The resolver takes `resolver.lexicon-archive-paths` (`RESOLVER_LEXICON_ARCHIVE_PATHS`) and
  lex-matcher `fuzzy.lexicon.archive-paths` (`FUZZY_LEXICON_ARCHIVE_PATHS`): comma-separated from the environment, or a
  HOCON list. The singular keys (`RESOLVER_LEXICON_ARCHIVE_PATH`, `FUZZY_LEXICON_ARCHIVE_PATH`) keep working as a
  one-element list. When the list is set it is the whole answer; a singular path it does not name is reported at
  startup and not read.
- **One declared layer, exactly as one build.** The archives merge by the compiler's own rule: one row per (normalized
  term, lang, target ref), DECLARED over METADATA, then the widest method, then the earliest provenance — the same table
  one build over all of the packages would write, with the same entry-table hash (`lexicon_artifact_hash`). A form two
  packages declare for two objects gets both readings. The stdlib rows every archive embeds (operator words, grounding
  and predicate triggers) are served once, so they add no duplicate candidate and move no score. Per-ref facts
  (`targets`) are copied; a ref in two archives takes the union of its `reachedFrom`. A fact the archives disagree on
  is WARNed and the first archive's value is kept. That includes a `reachedFrom` entry's `mandatory`, which the
  Binder's T3 rule decides on.
- **The snapshot hash covers the archives served.** With several archives the archive hash (the resolver's registry
  `snapshot_hash`, lex-matcher's reload clock) is a hash over the ids of the archives actually served, in declared
  order, so a change to any one is a new snapshot and lex-matcher's refresh picks it up. One served archive keeps its
  own id, as with one archive configured.
- **The first archive is the primary; the others degrade alone.** The primary keeps the single-archive posture: absent,
  unreadable or not a lexicon, it is WARNed and the layer keeps what it had loaded (nothing, at boot). An additional
  archive that is absent, unreadable, not a lexicon, undecodable, or declares a different `schemaVersion` from the
  primary's is served from its last good copy when it has one (WARN — a transient failure drops no served word), and
  otherwise skipped with an ERROR naming it and the reason. A broken or drifted additional archive costs only its own
  words. Each new layer logs `serving N of M lexicon archives` (with `skipped: …` when degraded), and lex-matcher
  exports the gauge `fuzzy_lexicon_archives_skipped`. With additional archives configured, a primary that cannot be read
  at boot is an ERROR naming it and every additional archive it leaves unserved (none is served without it), and the
  gauge counts those. The load lines count and name the archives merged, never just the configured ones:
  lex-matcher's `Compiled lexicon loaded: … from N of M archive(s)` and the resolver's
  `declared vocabulary from N of M lexicon archive(s) [...]`, each with `; skipped: …` when degraded.
- **One merge, in two services.** The merge lives in each reader as the same file (RS-24: no service-to-service
  import). The resolver's `verifyDeclaredLayerTwin` task, part of `check`, fails the build when the two copies differ
  in anything but their `package` line. Collite/ttr-core#190 asks for the merge in `ttr-lexicon` itself, beside the
  compiler's precedence rule.
- **Charts.** The `tatrman-service` library mounts `lexicon.configMapNames` beside `lexicon.configMapName`: the first
  ConfigMap where it always was, each further one at `<mountPath>.d/<configMapName>`. The resolver and lex-matcher charts
  then render the singular env var naming the FIRST archive — so an image older than this change still boots on it
  during a rolling deploy — and the list var naming all of them. A single-ConfigMap render is byte-identical to before.
- Unchanged: lex-matcher's `overlay-archive-path` (the LEARNED layer) stays its own source. The grounding kernels
  (chrono, money, geo) still read one archive: they read only the `ground:` slice, which every archive embeds from the
  stdlib.
### resolver — coordinated places take the reading they share: „Tržby pro Brno a Liberec“ is two stores (ttr-demo#62)

The coordination ruling — of two mentions joined by „a“ / „nebo“ / "and" / "or", the ambiguous one takes the reading
where they intersect, and nothing is asked — covered mentions of model objects only. On the Hartland demo's Czech world
„Tržby pro Brno a Liberec v roce 2025“ read `Brno` as the distribution centre "Brno DC" (the all-channel revenue's fact
reaches the warehouse, not the store) and left `Liberec` a bare place with a G3: the question could be answered as Brno
DC's revenue alone.

- **A place coordinated with a governed place is governed by the same anchor.** `Liberec` hangs on `Brno` by `conj`,
  not on `Tržby`, so it was nobody's governed value. A conjunct the NER typed a place or a person is now proposed as the
  anchor's governed pair, with the same scope, exactly like the place it is coordinated with — when the anchor took the
  value it is coordinated with. In „Tržby za elektroniku a Brno“ a measure takes no `elektroniku`, so `Brno` stays the
  bare place it was (a G3, or what a named-member profile reads it as).
- **The conjuncts meet where their readings intersect.** A conjunct's readings are what its own verdict admits with no
  scope applied: each half of its span gated on its own rows, as the broad pass gates it (never one tie band over two
  lookups' scores). One member entity and nothing else is one reading; several entities, or a declared model object
  tied with the value, make the conjunct ambiguous, and an ambiguous conjunct never imposes its entity on the others.
  When one conjunct has one reading, another has several, and the one is among the several, both keep that entity's
  members in place of their scope: `Brno` and `Liberec` bind `store.store_name`.
- **Conjuncts that already agree take their entity too** (ruled 2026-10-16). Two or more conjuncts with the same one
  reading keep its members even where the measure's scope does not reach it: „Tržby pro Liberec a Olomouc v roce 2025“
  (both only stores) binds two stores, where it was two G3s.
- Otherwise nothing changes — both ambiguous with the same readings („Brno a Plzeň“: each a store and a DC, read as
  two DCs by the measure's scope), unambiguous conjuncts that disagree, an empty intersection, a conjunct with no member
  reading — and the scope reads each conjunct as before (the Binder asks where it still ties).
- **An entity governor keeps its own scope.** The rule overrides only a scope the sentence did not name (a measure's
  fact); „Tržby prodejen Brno a Liberec“ reads both by the store word, as before, and now binds `Liberec` too. An anchor
  word declared for several entities governs too: it named an axis, only an ambiguous one.
- **Downstream.** Two `store.store_name` members under the all-channel revenue, whose fact has no relation to the
  store, is the intended reading: the query door finds no such relation and the question goes to the composer, never to
  a fast-path number.
- **Deploy with the query door's fix for several members of one attribute.** A coordination now often binds two
  members of the same attribute in one gap-free lattice („Tržby z prodejen pro Brno a Liberec“: two `store.store_name`
  under the store channel's revenue). The consumer's fast path must read them as one restriction (`IN`, one row per
  member), not as two equalities joined by `AND`, which match no row. Do not deploy this resolver ahead of that fix.
- Unchanged: a lone place („Tržby pro Brno“ → "Brno DC"). „Tržby v Brně a Liberci“ still reads "Brno DC" and leaves
  „Liberci“ a place: the store names are matched `TYPOS(1)` on the written form, and „Liberci“ is two edits from
  "Liberec", so no member row reaches it and there is nothing to intersect.
- No wire change.

### resolver — an adjective in front of a declared phrase is a mention of its own: „Měsíční“ is the month, never dropped (#237)
### resolver — a word in front of a declared phrase is a mention of its own: „Měsíční“ is the month, never dropped (#237)

„Měsíční tržby z tržiště v roce 2025“ came back with `tržby z tržiště` (the marketplace revenue measure), `roce` and
`2025` — and nothing for „Měsíční“: no mention, no gap. A caller reading the lattice answered one total for a question
asking for months. A declared multi-word phrase names its own extent, so the adjective in front of it was in no span,
and the mention layer headed its leftovers at nouns only. „Akční tržby z tržiště“, "Promotional marketplace revenue"
and "Stores with no marketplace revenue" lost their restriction the same way, and so did a modifier under a governed
value or a proper-noun run.

- **One rule for the words a mention stands without** (`SpanProposal.detachable`), read by the retry (#204) and by
  the new path alike: a head's determiners, its BARE adjectives and their conjuncts („Měsíční a čtvrtletní“). An
  adjective with words of its own stays: what it governs is a mention or a value of its own, and "How many" / "How
  much" is the count the slot hint reads. A word that restricts nothing vanishes by one test too
  (`FrameRolePreps.restrictsNothing`): the `silent-modifiers` list, and now the `count-heads` (`many`, `kolik`).
- Such a word in front of a declared phrase — in no span, hanging from a word a gated span covers — is proposed as an
  unbound mention over its own words, flagged `DomainSpanCandidate.leftOut`; the lookup round asks it like any leftover.
- **What it may bind is one rule too** (`MentionLayer.bindsModifier`), applied by the lookup round and by the re-gate
  (`resolve.gate:v1`): an OPERATOR („Průměrné“ → `op:avg`), or — for a calendar adjective — an ATTRIBUTE, declared so
  or of no declared kind, which R6" makes the GROUPING. Only a row that is the word's whole form: a partial match of a
  longer term („Dnešní“ ~ `není skladem`, the stock measure; „měsíčních“ ~ `po měsících`) is no reading of it. An
  adjective that reads as any other attribute stays a G1: no frame rule places it, and a bound mention with no role is
  one no consumer reads. A refused row is recorded on the gap as a hypothesis tried.
- R6" reads the calendar adjective in an adjective's place (`amod`, or a conjunct of one), by its surface as well as its
  lemma, against a `grain-adjectives` table that now holds Czech stems (`měsíčn*`): an inflected form whose lemma the
  analyser left blank still groups. It also fires on an attribute whose kind the registry did not declare.
- A calendar adjective is never offered to the grounding triggers, declared word or left out: „Čtvrtletní“ is one edit
  from the chrono trigger `čtvrtletí`, „Pololetní“ from `pololetí`, and neither names a period.
- A left-out mention is never the SUBJECT (R9: `FrameRoles.Input.subject`). The lattice names the left-out mentions in
  one rung-log entry, `{rung: "core", action: "left-out-modifier", mention_ids: [...]}`, which is what the re-gate reads.
- First-person possessives join `silent-modifiers` (cs `naše` and its forms, en `our`): with determiners left out
  too, „naše tržby z tržiště“ would otherwise ask what `naše` means.
- On the Hartland demo estate as of ttr-demo#74, which declares the Czech grain adjectives in every case form,
  „Měsíční“ binds `date_dim.month` as a declared word; on an estate that declares the grains only as adverbs, the
  lookup round binds it through `měsíčně`. „Denní“ and „Pololetní“ (no day or half-year grain) and „Akční“ /
  "Promotional" are G1s.
- Unchanged: a word in an operator slot that is no operator (`dalších 10 prodejen`, #58); a word a quoted literal hangs
  from; a universal-typed word („Letošní“, "Last year's"); an adjective inside a one-word anchor's own phrase.
- Known limits: `Resolution` (the pre-lattice outcome) carries no binding a lookup round makes for an unbound mention —
  a leftover or a left-out word; the lattice does. No consumer in this repository reads `Resolution.bindings` (golem-py
  reads `resolution_state` and `awaiting`). An adjective whose only words of its own are adverbs ("very large") is not
  proposed.
- No wire change: the rung-log action is a new value of an existing string field.

### resolver — a store word reads by its role: a filter asks, a word that governs a store name is the dimension (ttr-demo#62)

Where the lexicon gives one word two readings — a dimension (`er.entity.store`) and a fact a channel term is pinned to
(`er.entity.store_sales`) — the sentence's slot decides. Counting and grouping already chose the dimension and comparing
chose like with like. Two places did not follow the ruling:

- **A filter now asks.** „Tržby prodejen v roce 2025“ / "Revenue of stores in 2025" bound the channel without a question,
  because a filter under a measure head preferred the fact. A filter no longer decides a dimension-vs-fact tie (the fact
  itself or one of its measures): the mention keeps both readings, a `GAP_KIND_G2_AMBIGUOUS`, and the clarification
  offers both, each with its `object_kind`. The reachability rule still runs, so a reach the model declares can still
  prove the readings equal (collapse to the dimension, `equivalents`) or the fact the wrong one. A filter tie with no
  dimension in it (an attribute and a measure) is decided as before. Declared phrases („tržby z prodejen“, "store
  revenue") never reach the tie: the phrase is one candidate with one target.
- **A word that governs a value names the object with members.** That slot rule looked for the value's
  `anchorHeadToken`, which span proposal never sets on a governed value, so it never fired. It now reads the parse: a
  governed value whose head hangs from the span's head. „Tržby prodejny Praha v roce 2025“, "Revenue of stores in Praha"
  and "Stores in TN" bind the store dimension (the name or state binds its member as before), where the first two bound
  the channel and the last asked between the two readings. A noun hanging by `conj` is the word's sibling, not
  its value, and does not count ("Compare stores and warehouses").
- **Coordination: only an unambiguous sibling decides** (ruled 2026-10-14). Of two mentions joined by „a“ / „nebo“
  / "and" / "or", the one with two readings takes the reading they share („Srovnej prodejny a web“, "Revenue of
  stores or web": the channel; „Srovnej prodejny a sklady“: the dimension), as before. A sibling with two readings
  of its own (an entity with its own measure counts as one) now lends no kind, so nothing is preferred and the
  question asks; before, a sibling whose two readings shared a kind still decided.
- **In coordination a measure stands for its fact.** Where the store word's channel reading is the store-channel
  revenue (a `measure` of `store_sales`) and its sibling is a channel fact (`web`, `tržiště`: `entity_with_measures`),
  the two intersect on the channel: „Srovnej prodejny a web“, „Tržby prodejen a webu / webu a prodejen / prodejen
  a tržiště v roce 2025“ bind the store revenue instead of asking. A sibling that is a measure lends its fact's kind
  the same way. Two readings that both belong to the sibling's family still tie, and the tie asks. Only the
  coordination slot reads a measure this way.
- No wire change.
### resolver — a grounding kernel's question reaches the user (#231)

chrono answers `AWAITING_CLARIFICATION` when a date has two readings: a bare future month ("Marketplace revenue in
November" in October is November of this year or of last), and, with #214, the ambiguous „minulý rok / měsíc /
čtvrtletí“. The resolver dropped that answer as "not grounded", so a caller got a DATE with no range and nothing to ask.

- **Fresh:** the kernel's question becomes the resolver's own `awaiting`, under its own resume token. One option per kernel
  option: `id` `P:` + the kernel's id (`P:202511`; `@<span start>` is appended only if two spans offer the same id),
  `label` as the kernel wrote it, `span` the date it answers, `object_kind: "period"`, and the new **`Option.grounding`**
  (`kernel`, `kind`, and `normalized_value`, the kernel's interval). `target_ref`, `resolved_id`, `entity_type_ref`
  and `member_of` stay empty. The lattice carries the value as before plus a `G2_AMBIGUOUS` gap on it. The answer is an
  `awaiting` and not a `resolution`, exactly as when the gate asks.
- **Order:** when the gate also asks, both questions travel in one `awaiting` under one token. The gate's options come first,
  where they always were, then each kernel question in span order. A caller asks one span at a time, and the token redeems
  one pick per span. The MCP door's summary now lists them as successive questions.
- **Resume:** picking a `P:` option puts the kernel's question back to it with `clarification_answer_id`. The question is the
  SIGNED one: the same span, question text, earlier questions, reference date, locale and package. The resume request's own
  context is ignored, because a later reference date or a longer conversation can make the same words name another period.
  The answer is grounded through the OK path: a DATE binding in `resolution`, and in `resolution_state` exactly one value
  (GROUNDED, the interval, the anchor column as its attribution, no gaps). A caller folds it into its lattice by span.
  It never asks again. A pick the kernel will not ground is `FAILED_PRECONDITION`, and a kernel that cannot be reached is
  `UNAVAILABLE`.
- **Wire:** additive. `Option.grounding = 9`. The resume token gains `kernelQuestions` and `kernelOptionId`, which are
  encoded only when present, so a token with no kernel question is byte-for-byte unchanged. A resolver older than this one
  cannot read a token that carries a kernel question.
- **A period with nothing to count from is named.** chrono refuses an anaphoric period with no single period of its unit in
  the conversation ("the previous year" after a question naming two years) as `UNGROUNDABLE`, code `no_anchor` (#214). The
  value stays an ungrounded DATE, and the lattice now names it with a round-0 rung-log entry
  `{rung: "core", action: "ground-unanchored", value_ids: [<the value>]}`, one per value. A consumer that would read an
  ungrounded period against today must not read this one so; it asks which period is meant. Additive: a new rung-log
  action, no new field, and no entry at all on a lattice without such a value.
- **golem-py** (the reference golem) keeps an option's `object_kind`, and redeems a `period` pick through the core's
  `Resolve(resume{token, selected_option_id})`, folding the answered date into its own value by span and closing the G2.
  It used to put the pick to the gate as a hypothesis with a blank ref. A refused pick (`FAILED_PRECONDITION`) leaves the
  gap open with the user's answer recorded.
### chrono — a relative period reads by its kind: the reference date, the conversation, or ask (#214)

"Marketplace revenue in 2025" → "And the year before?" grounded to the current year, and "And the previous
year?" to the year before the reference: every relative year, month and quarter read against
`reference_datetime`, whatever the conversation was about. The scope word now decides what a year, month or
quarter is read against.

| Kind | Read against | Year | Month | Quarter |
|---|---|---|---|---|
| deictic | the reference date | this year, last year, the year before last; letos, letošní, tohoroční, loni, vloni, loňský, minuloroční, předloni, předloňský | this month, last month, the month before last; tento měsíc, předminulý měsíc | this quarter, last quarter, past quarter, the quarter before last; toto čtvrtletí, poslední čtvrtletí, předminulé čtvrtletí |
| anaphoric | the period of that unit the conversation is about; the reference date when it names none | the previous year, the prior year, the year before; předchozí rok, předešlý rok | the previous month, the prior month, the month before; předchozí měsíc, předešlý měsíc | the previous quarter, the prior quarter, the quarter before; předchozí čtvrtletí, předešlé čtvrtletí |
| ambiguous | ask when the two readings differ | minulý rok (every case form) | minulý měsíc | minulé čtvrtletí |

- **The conversation's period** of a unit is the one the nearest question naming a period of that unit names:
  `GroundRequest.question_text` first, then `GroundingContext.prior_questions`, newest first. A year is named by
  a written year ("in 2025", „v roce 2025“, "March 2025", "Q2 2025"), a month by a month with its year or a
  yearless month in a question whose year is known, a quarter by "Q2 2025", "2025Q2", „2. čtvrtletí 2025“ or
  "the second quarter of 2025". An earlier question's own relative word is read the way chrono read it then,
  so the words chain: 2025 → "And the previous year?" (2024) → "And the previous year?" (2023).
- **No anchor, no fallback:** when the nearest question naming the unit names several periods ("in 2024 and in
  2025"), a four-digit number it does not say is a year ("Marketplace revenue 2024 vs 2025"), or a period chrono
  asked about, an anaphoric word — and the anaphoric half of „minulý …“ — is `UNGROUNDABLE` with the new
  message code `no_anchor`, which says why. It is never read against the reference date, and never handed to the
  LLM fallback.
- **A year chrono asked about is no year to lean on:** a month or quarter in it („A v březnu minulého roku?“, which
  asked) is no anchor for the next anaphoric word („A předchozí měsíc?“ is `no_anchor`, not February of the
  reference year), and a date that names no year after it („A minulý rok?“, then „A v září?“) is `no_anchor` too,
  not the reference year's September — both readings of the asked year differ from the reference year. A question
  naming several years still leans a yearless date on neither: the reference year, as before.
- **„minulý …“ asks only when its readings differ:** `AWAITING_CLARIFICATION` with the deictic reading first and
  the anaphoric one second. With no period of that unit in the conversation, or with the current one, it grounds
  without asking. A month in an ambiguous year („v březnu minulého roku“) asks between the two Marches.
- **Clarification options:** an option's `id` is its period code — `yyyy` for a year (a year interval still
  carries no `period_code`; the id is made from its span), `yyyyMM`, `yyyyQn`, `yyyyMMdd` for a day — and
  `clarification_answer_id` resumes to it. The resume re-reads the span, so it must carry the same
  `question_text` and `prior_questions` as the request that asked. The `label` names the period in the request's
  language: "2025", "February 2025", "Q1 2025"; for a `cs` locale „únor 2025“, „1. čtvrtletí 2025“. It no longer
  carries the code (the bare future month was "December 2026 (202612)", now "December 2026").
- **Unchanged:** weeks keep reading against the reference date; a rolling window ("last 3 months", „posledních
  30 dní“) is not a period word; a span that writes out its year is that year (#213); „poslední“ is a scope word
  for a quarter only. „letos po měsících“ is now the year; it was the current month.
- The resolver still drops a kernel's `AWAITING_CLARIFICATION` (#231), so until it carries the question to the
  user, a „minulý …“ that asks reaches the consumer as an ungrounded date.

### resolver — a value's attribution names a member, never a model object („v roce 2025“, „marketplace revenu“, #227)

„Porovnej tržby z tržiště a z webu v roce 2025“ and „10 nejprodávanějších produktů na tržišti v roce 2025“ came back with
`roce` as a VALUE attributed to `er.entity.date_dim.year` — the column itself, bound as if it were one of its own
members — and "marketplace revenu in 2025 by month" did the same with the all-channel revenue measure on `revenu`. The
contract (`resolver.proto`) is that an attribution binds a member (`<attribute_ref>#<id>`); a consumer that reads values
as restrictions compares the column to its own name. In „Tržby z tržiště po čtvrtletích v roce 2025“ the same `roce` was
a mention bound to the `ground:chrono` trigger, FILTER, with `2025` narrowed to chrono.

The noun `roce` hangs from decides it. Under a declared multi-word phrase (`po čtvrtletích`) nothing proposes it, so the
mention layer takes it and asks its trigger. Under a one-word anchor of an entity (`webu`, `produktů`) span proposal
offers it as that entity's governed value; its open sibling reads it as `date_dim.year` (`za rok`, by the lemma), the
lattice made every value-origin span a value whatever it read as, and the trigger was never asked — only mentions were
trigger spans. `revenu`, tagged PROPN, took the proper-noun path to the same place.

- A word proposed as a value (an anchor's governed argument or its open sibling, a proper noun, a NER entity) that no
  member reads is now a MENTION when:
  - a grounding trigger claims it, whether the lookup read it as a model object or found nothing. It is exactly the
    mention the mention layer makes of the same word elsewhere: bound by the trigger alone, and absent from
    `Resolution.bindings` too. „v roce 2025“ now reads the same under `webu` and `produktů` as under
    `po čtvrtletích`, on an estate that declares `za rok` and on one that does not: `roce` → `ground:chrono`, FILTER,
    `2025` narrowed to it;
  - otherwise, its best reading is a model object: a mention bound to that object, with the evidence it had (`revenu`
    → `er.entity.channel_sales.ext_sales_price`, `letech` in „v letech 2024 a 2025“ → `er.entity.date_dim.year`).
- Such a word is now asked about grounding triggers on the broad pass, as the mention it would become (unanchored, so a
  trigger it matches fuzzily classes the same under any noun): one more slot per value-shaped span on the same
  `BatchMatch`. A literal run, a quoted literal, a member phrase, a named member, a dual reading and a word with no head
  are not asked.
- A value never carries a model object, on the door as in the lattice. Every gated span is settled once its contenders
  are in — after the broad pass and after every lookup round — before the lattice, the round planner or
  `Resolution.bindings` reads it. A value no mention can be (a code, a dual reading) loses its model-object readings: one
  that read only as an object is unattributed (G3/G4) and asked again like any other, rather than bound to the column;
  a tie only an object made is no tie. `MODEL_OBJECT` also joins the classes that are never an attribution
  (`OPERATOR`, `GROUNDING_TRIGGER`, `STRING_PREDICATE`), the backstop for the re-gate.
- Unchanged: a member still binds as a value (`pro Brno DC` → `warehouse_name#Brno DC`); a value-shaped word that found
  nothing and no trigger claims stays an unattributed value; grounded values; a declared anchor.
- Not in this change: a typo inside a declared multi-word phrase ("marketplace revenu") is still not tried as the
  phrase — span proposal matches declared phrases word for word — so `revenu` binds the all-channel measure on its own.
- No wire change.

### logging-config — logging a response can no longer fail the call, and a failed call's status names its exception (#197)

`ResolverService/Resolve` closed `UNKNOWN` with an empty message on some turns: „10 nejprodávanějších produktů na tržišti
v roce 2025“ every time, and "Marketplace revenue in 2025 for Memphis DC" only in the minutes after a restart. Since #202
the close line names the cause: `java.lang.StackOverflowError at java.base/java.util.regex.Pattern$Branch.match`.
- **Why it happened:** both turns ended in a clarification, and the resume token signs every option offered (8 450
  characters for 20 options).
  - With `grpc.in` at DEBUG, `IncomingCallLoggingInterceptor` renders each response for its log line and masks secret
    fields first. The mask walked a quoted value with a regex that recursed once per character, so a long token
    overflowed the stack of the thread sending the response.
  - The pipeline had already answered; the log line failed the call. grpc-kotlin closes a thrown call with
    `Status.fromThrowable`, which is `UNKNOWN` with no description.
- **Why only sometimes:** the overflow length depends on how warm the JVM is. On a 1 MB stack it was about 1 000
  characters cold and about 4 100 warm, hence the window after a restart.

- **The mask:** it walks a quoted value with a possessive loop, which `java.util.regex` runs iteratively, so a value of
  any length is masked. It matches exactly what it matched before.
- **Rendering:** rendering a payload for a log line never throws into the call. A payload that cannot be rendered is
  logged as `<unrenderable payload: <exception class>>`.
- **Status description:** a call that closes with a cause and no description (a handler that threw) now gets one: the
  exception's class, then the first line of its message with secrets masked and cut at 200 characters. Example:
  `java.lang.IllegalStateException: …`.
  - A status that already has a description is passed on unchanged.
  - The serving side's WARN close line is unchanged: class and throw site only, with the message and stack at DEBUG.
  - The message does reach the caller's logs: a Kotlin caller's `OutgoingCallLoggingInterceptor` logs the description
    at WARN, and `query` forwards a downstream failure's message in-band, so query-mcp returns it as the tool's error
    text. That is intended: what crosses is one line, secrets masked, at most 200 characters.
- **Scope:** every service that installs `IncomingCallLoggingInterceptor` (chrono, dispatch, geo, money, query, resolver,
  translate, validate, worker-mssql, worker-postgres). No proto change.

### resolver — a compared value names its own object, never the operator („Porovnej tržby z tržiště a z webu“, #207)

„Porovnej tržby z tržiště a z webu v roce 2025“ came back with `webu` → `op:compare` in `Resolution.bindings`
(`Domain.entity_type_ref`), while the binding's own candidate and the lattice both said web revenue. Without the operator
word („Tržby z tržiště a z webu v roce 2025“, „Srovnání …“, „Podíl webu na tržbách“) the same binding was named
`unknown`. The lattice was right throughout; the door was not.

The value binds in a lookup round, which asks the matcher across all categories, and lex-matcher answers such a lookup
with `category = "unknown"` on every row: it has no category to stamp. The door named a declared binding by the type that
claims its category, so it named this one `unknown`. An imperative operator word (`Porovnej`, `Srovnej`, `Compare`) is
confirmed the same cross-category way (#58), and its type was registered for the request under that row's category, so
the operator claimed `unknown` and every round-bound value in the question was named after it.

- An operator confirmed for a command or count word is registered under its own ref (`op:compare`), which is the
  matcher's category key for it. The broad pass now asks the word in that category and binds it there; it used to ask `unknown`,
  which answers nothing, and bind it one lookup round later. The binding is the same; the rung log shows it under the
  core pass.
- A declared binding whose category no declared type claims is named by the object it targets (the part of the target
  ref before `#`), which is what its candidate and the lattice name. A clarification option is named the same way.
  Broad-pass bindings are named exactly as before: their category is always a declared type's.
- No wire change.

### resolver — a year the NER typed a number is a date on its anchor („Store revenue 2025“, „za 2025“, #206)

"Marketplace revenue 2025", "Store revenue 2025" and „Tržby z tržiště 2025“ left the year grounded but unattributed
(`GAP_KIND_G3_UNATTRIBUTED`), while "… in 2025" attributed it. „Tržby z prodejen za 2025“ was worse: the year was dropped
with no gap at all, and the consumer's default period answered instead. The NER is where they part: Stanza types the bare
year `CARDINAL`; NameTag types it `n_` / `nc` (a number) bare and after *za*, *ve*, *během*, but `ty` in „v roce 2025“.
A number is never offered to the date kernel; after a noun with no preposition it reads as a code (#139), and after a
preposition nothing read it.

- A number the NER typed `MISC` is now offered to the date kernel as a DATE when it is one four-digit token in 1900–2999
  with nothing but punctuation and at most one preposition hanging off it, and either
  - **no preposition**: it hangs off a word of a mention whose top binding is a **measure** (object kind `measure`) and
    stands right after that mention (punctuation aside); or
  - **a temporal preposition**: its preposition (lemma or surface) is in the new `frame-roles.temporal-preps` table —
    shipped `cs = [za, v, ve, během]`, `en = [in, for, during]`; an estate override without the key offers nothing.
- It stays a DATE only if the kernel grounds it to an anchor column; otherwise it is exactly what the NER said. Attributed,
  it is the same value `in 2025` gives.
- Unchanged: a number with a unit under it („Tržby za 2000 Kč“ — Stanza makes `2000` the head with `Kč` beneath), before
  the measure (a count; „v 2025 kusech“), a bare number after anything that is not a measure (`Revenue of store 1042`,
  „Prodejna 1042“, an `entity_with_measures` such as `Store sales 2025`, which stays G3), and anything not a four-digit
  year (`top 10`, `501001`). Range prepositions (*od*, *do*, *since*, *until*, *through*) are deliberately not in the
  table: the kernel reads the year alone, and „do 2025“ is not the year 2025. A bare year the parse hangs off one measure
  while it stands after another (`Revenue and stock on hand 2025`) is ambiguous and stays G3.
- No wire change.
### resolver — a misspelt word of a longer member value is not offered as that value (#208)

"Marketplace revenue in 2025 for Allen" asked whether `Allen` meant the warehouse Allentown DC or the product
"ablen stpriationought": `allen` is one edit from `ablen`, and the product's other word is not in the question at all.
`fuzzy.match:v2` scores how well the question's words are matched, so a one-word question one edit from any word of any
name scores 0.85 whatever the rest of the name says, and the two sat in one tie band. Alone in its band, the same kind
of row bound outright ("for Ablin" became a filter on that product).

A member row is now WEAK, so never bound and never offered, when both hold:

- every word of the question it matched, it matched by a **typo** (no exact and no prefix match), and
- those words carry **no more than half** of the value's weight: the row's `provenance.coverage` (the IDF-weighted share
  of the value the question reached) is at most 0.5.

So `Allen` binds Allentown DC (the start of `Allentown`, typed right). Unchanged: one exact word of a name ("Memphis" →
Memphis DC); a typo on the word that carries most of a name ("Alentown" → Allentown DC: `DC` ends every warehouse name,
coverage 0.68); a misspelt whole name ("Dalas DC"); a typo next to an exact word ("Voltaic Monitr"); declared terms; and
rows with no per-word provenance (the v1 engine). No wire change: lex-matcher already sends both fields on every v2 row.
### resolver — an article no longer stops a mention binding, and an unknown modifier is reported, not swallowed (#204)

In English, a mention with an article or an adjective in it did not bind, even when its head noun does on its own:
"the marketplace", "the web", "Total revenue" and "What share" all came back `G1_UNBOUND`, while "marketplace", "web",
"Revenue" and "share" bind. Span proposal folds a noun's `det` and `amod` dependents into its mention, the matcher was
asked about the whole phrase, and the estate declares the word, not the phrase. A follow-up like "And on the web?"
could not read as a change of view, and "What share of …" lost its ratio operator.

- **A mention whose phrase binds nothing is asked again as its head**, without its determiners (with whatever hangs
  from them) and its bare adjectives. A phrase that binds, or is ambiguous, on its own keeps its answer; a phrase the
  estate declared word for word ("marketplace revenue") is never asked without some of its words. A binding reached
  this way has a `producer.algorithm` ending in `+core`.
- **What becomes of the words left out:**
  - **Silent:** a closed, per-language list of words that restrict nothing may vanish. The mention keeps its span and
    binds with no gap ("Total revenue", "the marketplace", "What share"). The list is data, `silent-modifiers` in
    `frame-roles.conf`: en `the`, `a`, `an`, `what`, `which`, `total`, `overall`, `entire`, `whole`; cs `celkov*`,
    `úhrnn*`, `vešker*`, `kter*`, `jak*` (surface or lemma, case and diacritics folded, `*` a prefix). An override file
    without the key keeps the shipped table.
  - **Residue:** every other word left out (a determiner such as `no`, `all`, `these`, or an adjective such as
    "promotional", „akčních“) surfaces as an unbound mention of its own, `G1_UNBOUND` over its own words, with no frame
    role. The head then binds over its own words only, so "Podíl akčních tržeb" reads revenue and the ratio bound,
    „akčních“ not understood: a consumer asks or composes rather than answering the unrestricted number.
- **A modifier the lexicon knows cancels the retry.** Each left-out adjective, and each left-out determiner that is not
  silent, is asked across every category and class. If a row that is not member data is that word's whole form at the
  bind floor (a term, an operator, a grounding trigger), nothing is left out and the mention stays as it was ("the
  largest stores": `largest` is an operator word). A longer term that only holds the word does not count: under
  `fuzzy.match:v2` the one-word question "total" scores 1.0 against any longer term containing it, and "Total revenue"
  still binds. A declared modifier ("Monthly") was never folded in the first place. An adjective with words of its own
  ("How many stores") is kept.
- **Asked only when it decides something.** That question reaches every class, member data included, so it is put
  only for a head about to bind without the word: never for a phrase that bound as written, nor for a head that found
  nothing.
- **Where it is asked:** an anchored mention in the broad pass, as one more slot of the same `BatchMatch`, scoped to the
  anchor's categories (the left-out words are asked about after the gate, for the heads it took); any mention still
  `G1` (including the nouns no anchor proposes, such as "What share") in the lookup round, as its head only in a round
  after its phrase missed, and after every other gap's own question in that round.
- The rule is the same in every language. Czech has no articles, but „Celkové tržby“ now binds with no gap, and
  „nejvyšší podíl“ binds `podíl` with „nejvyšší“ reported.
- No wire change. One new config table (`frame-roles.silent-modifiers`).
### query-mcp — an MCP session nobody uses expires, and a `DELETE` ends one at once

query-mcp kept every MCP session it ever opened. The MCP SDK ends a session only when the client sends `DELETE`
with the session's `mcp-session-id`. A client that opens a session per call and only closes its connection left
behind, on every call, the session's transport, a per-session SDK server with its notification job, and the
session's standalone GET stream, parked on a socket in `CLOSE_WAIT`. The SDK's own close only closes that stream's
output, which does not end its handler, so even a `DELETE` left the stream behind.

- **`ktor-configurator`** gains `Application.mcpStreamableHttpWithSessionExpiry(path, idleTimeout, sweepInterval,
  timeSource, block)`. It mounts the SDK's Streamable HTTP transport and returns an `McpSessionRegistry` (open count,
  `expireIdle()`). A background sweep (every `idleTimeout / 4`, clamped to 1–30 s) closes each session that no POST
  or DELETE has used for `idleTimeout`: it ends the GET stream, closes the SDK server (cancelling its notification
  job) and drops the transport. A request still carrying the old id is answered 404, which by the MCP spec tells the
  client to start a new session. A session with a request in flight is never expired; its clock restarts when the
  request ends. A `DELETE` takes the session out of the registry before the SDK answers, and the rest is closed
  after. Each removal logs one INFO line with the reason and the number of sessions still open.
- **query-mcp** mounts its transport with it. New config **`query-mcp.mcp.session-idle-timeout-seconds`**
  (`QUERY_MCP_SESSION_IDLE_TIMEOUT_SECONDS`), default **600**, must be positive. New gauge
  **`query_mcp_open_sessions`**; the startup line names the timeout.
- **Upgrade:** a client that keeps one session across calls and goes quiet for longer than the timeout gets 404 on
  its next call and must initialize again, as after a restart. No wire change. The repo's other MCP doors still
  mount the SDK transport directly.
### chrono — a span that writes out its year is that year, or nothing (#213)

With the lexicon's `ground:chrono` trigger slice loaded, a span that said both a period word and a year read as a
period around `reference_datetime`: "the year 2025", "calendar year 2025" and "rok 2025" grounded to the reference
year, "week 12 of 2025" to the reference week, "the last quarter of 2025" to the quarter before the reference. The
rules that read a period relative to the reference no longer read a span that writes out its own year.

- **A year-only span is that year:** "the year 2025", "year to date 2025", "v roce 2025", "rok 2025", and with a
  scope word beside it, "this year 2025" and "minulý rok 2024".
- **A period *of* a stated year is ungrounded:** "the second quarter of 2025", "the last week of 2025", "week 12 of
  2025", "the first month of 2025", "the second half of 2025", "druhé pololetí 2025". No rule reads one yet, and
  the whole year would be a confident wrong number; a date value with no range lets the consumer fall through. Some
  of these were the whole of 2025 before ("the second half of 2025"); none is now. "Monthly", "quarterly" and the
  Czech adjectives (*měsíční*, *čtvrtletní*, …) name a grain, not a period, and do not count.
- **Unchanged:** a rule that reads the period itself still wins ("the month of March 2025", "15.3.2025",
  "fiscal year 2025"); a span with no year of its own still reads at the reference ("last week", "this month",
  *minulý měsíc*, a bare "fiscal year" or "quarter").
### A calendar word inside a grain is the grain, not a date

English NER types the calendar word of a grain phrase a date, and the resolver grounded it as one beside the
grouping the estate declared. "Marketplace revenue by month in 2025" restricted the question to the current
month AND 2025; "Store revenue by month" to the current month alone; and "Marketplace revenue by quarter in
2025", where the NER typed `quarter in 2025` as one span, was grounded as the current quarter, with 2025 lost.
Where a declared phrase the matcher confirms as a model object shares words with a date, the words are now the
phrase's: the date keeps only the rest (`2025`), and a date with nothing left is not grounded at all. A word
that bounds the date stays with it ("by month since 2024" keeps `since 2024`), and the cut date drops the NER's
normalisation of the wider span. A declared one-word grain the NER typed a date ("Monthly marketplace revenue")
is proposed and binds like any other declared word, and a calendar adjective naming an attribute is a
`FRAME_ROLE_GROUPING`: one listed in the new `frame-roles.grain-adjectives` table, or one the NER typed a date
by itself. Any other adjective naming an attribute keeps the role it had. A phrase the matcher does not confirm
takes nothing, so a grain the estate never declared reads as before.
### Veles serves the layouts committed next to the model

A layout — a schema, the cards it shows, where they sit — saved from the Studio Viewer as a `.ttrg` (with its
`.ttrl` sidecar when there is one) and committed under the model root is now served to every viewer of that
model. Veles reads the layout files with each model load, resolves their cards against that model, and answers
two new read routes (VL contracts §6):

- `GET /model/layouts` — every layout, by schema then name: `name`, `schema`, `objectCount`, `missingCount`,
  `ambiguousCount`, `hasPositions`, `source` (the path under the model root), and the `modelVersion`.
- `GET /model/layout?name=` — one layout: its cards as full qnames, their positions, `mode`, `skin`,
  `collapsed`, the references it names that the model lacks (`missing`) or holds more than once
  (`ambiguous`, with the candidates), relations it lists (`ignored`), where its positions came from
  (`positionsFrom`: `in-file` | `sidecar` | `null`), `source` and `modelVersion`. Every field is always
  present, empty ones as `[]`, `{}` or `null`. A name that is not an identifier is `400 {"error":"bad name"}`;
  an unknown one `404 {"error":"not found"}`. Both routes answer `503` until a model is loaded.

A layout file that does not parse, or cannot be read, is left out and listed in `/status` under the new
`issues` array (`layout layouts/sales.ttrg: …`; a sidecar's finding names the `.ttrl`); the model loads
regardless. Two files that declare the same layout name are both left out, each listed with the other's path —
which one a viewer gets never depends on file order. A sidecar the viewer opens Veles serves too: what it does
not use (a `viewport`, an unknown canvas property) is skipped. Both routes are GET-only, like the four read
routes before them; committing to the model's repository is how a layout is published. Requires the TTR
toolchain 0.15.0.

### A date with no year takes the year the conversation is about

chrono read a month or day that names no year at the reference year, even when the question around it named
one: in "Which products sold out in October 2025? — all of October", the bare "October" was October of the
current year. A yearless date now takes its year from, nearest first, the span's own words ("last year in
October"), the question it is in, and the user's earlier questions; the first text that names a year decides,
and one naming several leaves the date as before. A bare number is not read as a year (it looks the same as an
amount), and relative periods ("last month") stay relative to `reference_datetime`.

Czech says a year as an adjective as often as an adverb, and every form counts, in any case: *letošní prodeje*,
*tohoroční*, *loňské výpadky zásob*, *vloňský*, *minuloroční*, *předešlý rok*, *předloňský*, *předminuloroční*.
The one-word adjectives the resolver did not yet type as a period (*vloňský*, *tohoroční*, *minuloroční*,
*předminuloroční*, *předešlý rok/měsíc*) now are, and chrono grounds each to its year. A bare *roční* stays
"annual".

- **`grounding.v1` `GroundingContext.prior_questions`** (8, new): the user's earlier questions, newest first.
- **`resolver.v1` `ResolveContext.prior_questions`** (4, new): the resolver passes it through to the grounding
  kernels unchanged. Additive: a caller that does not set it gets the question-only reading.

### Shipped defaults name no pilot estate

Defaults baked into the images named one pilot deployment. They are now neutral; a deployment that set its own values
is unaffected.

- **dispatch `world.default-connection`** is `mssql-default` (was the pilot's connection id), and **worker-mssql's
  shipped env-driven connection template** has the same id, so the two still pair up with no further config when
  `MSSQL_DB_*` activates the template. Upgrade: a deployment that routed to the old id by default and served it from
  its own connection block sets `WORLD_DEFAULT_CONNECTION` (or renames the block).
- **geo's Nominatim User-Agent** is `tatrman-geo/1.0 (+https://github.com/Collite/ttr-server)`, in the service default
  and in the chart (`geo.nominatim.userAgent`, was `tatrman-geo/1.0`); it still identifies the application as the OSM
  usage policy requires, and `GEO_NOMINATIM_USER_AGENT` / the chart value still override it.
- **identity's Keycloak realm** defaults to `tatrman` (the umbrella chart's dev IdP realm; was the pilot's). It is read
  only in `db` mode; `KEYCLOAK_REALM` sets it.
- **identity's ERP user source ships no SQL.** Its four reads were one ERP's schema, hard-coded, with a fallback email
  domain to match. They are now configuration, `erp-database.queries.{users, roles, user-roles, role-hierarchy}`
  (`ERP_USERS_QUERY`, `ERP_ROLES_QUERY`, `ERP_USER_ROLES_QUERY`, `ERP_ROLE_HIERARCHY_QUERY`), each returning the columns
  `infra/identity/README.md` lists, plus `erp-database.fallback-email-domain` (`ERP_FALLBACK_EMAIL_DOMAIN`). While any
  query is unset the ERP source is skipped with a WARN and no ERP connection is opened. **Upgrade:** a `db`-mode
  deployment that runs the ERP sync (`WHOIS_ERP_SYNC_ENABLED=true`) sets the four queries for its ERP, and the fallback
  domain if it relied on one; without a domain a user with no email is skipped rather than merged with others on a
  blank email. `json` mode (the chart default) is unaffected.

### meta-mcp — tool descriptions give Hartland examples

The examples in the meta-mcp tool descriptions and manifests (the package filter, `get_model`'s package list,
`resolve_area`'s area, `get_object`'s ids, `get_roles_for_entity`'s qname) named a client's model packages; they now
name the public Hartland demo model that Veles serves by default (`hartland`, `er.entity.item`,
`db.dbo.customer_address`, `er.entity.store_sales`). The `meta.v1` proto comments follow. No behaviour or wire change.

### veles — a model source that fails to load no longer hides behind a bundled model (#180)

When the git model source could not be loaded (a bad token, a wrong branch, no network), Veles quietly served the
sample model it bundled, and `/ready` reported UP. It now serves only what it was configured to serve.

- **No fallback by default, and no bundled model.** A failed source leaves Veles with no model (the built-in stock roles
  only). A fallback is opt-in: `METADATA_GIT_FALLBACK=local-model` with `METADATA_TTR_ROOT=<dir>` serves that directory
  while the repository is unavailable, never merged with it.
- **`/ready` waits for the configured source.** 503 until every configured source has loaded at least once (a load
  that finds no model objects does not count) and its model is swapped in; the body names the source and its last
  error. An empty `METADATA_GIT_REMOTE_URI` configures no source: an error at startup, and never ready.
- **`/status`** gains `ready` and `sources[]` (what each source reads, credentials redacted; `loaded`,
  `last_attempt_at`, `last_success_at`, `last_error`, `consecutive_failures`, `failures_total`, `serving_fallback`);
  **`/metrics`** gains `veles_model_source_load_failures_total{source}` and `veles_model_source_loaded{source}`.
- A source that has never loaded is retried from 5 s backing off to 60 s, instead of waiting for the next scheduled
  refresh.
- **The default model source is the public Hartland demo model**: `https://github.com/Collite/ttr-demo.git`, branch
  `master`, sub-path `model` — in Veles' own defaults and in the chart (`veles.metadata.gitRemoteUri`, and the new
  `veles.metadata.gitBranch` / `gitSubdirectory`, which render nothing when `veles.extraEnv` already sets
  `METADATA_GIT_BRANCH` / `METADATA_GIT_SUBDIR`). Set all three to serve your own model: an install that overrides only
  the URI now looks for branch `master` and sub-path `model` in it.

### resolver — a Czech date the NER typed in parts is grounded as one date („v říjnu 2025“)

*„Které položky tam byly v říjnu 2025 vyprodané?“* grounded **„říjnu“ as October of the current year** beside a
separate whole 2025. NameTag (CNEC 2.0) types a written date two ways, and which one is not predictable from the words:
„v květnu 2025“ comes back as one container entity (`cnec:T|B-tm`), „v říjnu 2025“ as two bare ones, a month (`cnec:tm`)
and a year (`cnec:ty`). Each universal was grounded on its own, so chrono got a month with no year and read it against
the reference date, as it must for a bare month.

- `UniversalExtraction.extractUniversal(parse, text)` joins bare `td` (day) / `tm` (month) / `ty` (year) DATE parts that
  touch across whitespace only, in calendar order, into the one date the user wrote („říjnu 2025“, „15. října 2025“). The
  joined binding carries NameTag's own container code (`cnec:T|B-<first part>`), so both shapes read the same downstream.
- Two years („2024 a 2025“), a year before a month, a coordination („v říjnu a listopadu 2025“) and parts separated by
  anything but whitespace stay as they came. Without the question text (the parameter defaults to blank) nothing is joined.
- chrono itself needed no change: it already reads every cs case form with a year (nominative, genitive, locative,
  „za …“, „během …“), and a bare month stays reference-relative. Both are now pinned by a table over all twelve months.
- No wire change.

### resolver — a mention is also looked up by its dictionary form

On a Czech estate, *"… za produkty začínající na „Voltaic“ podle kategorie"* filtered the CATEGORY
column by the prefix (0 rows), and *"hodnota portfolií našich klientů"* left both objects unbound.
The estate declares an object by its citation form (`produkt`, `portfolio`, `klient` — every entity
label is one) with method `EXACT`, and the broad pass asked the matcher only about the words as
written: `produkty` never met `produkt`, and bound the next row in reach instead (the English alias
*product category*, by token + typo).

- **One more slot in the same `BatchMatch`** for an anchor phrase whose single content word (its
  determiners left out) has a lemma that differs from what was written. Its rows are folded back
  onto the mention's own slot before anything reads the response; the batch shape every positional
  reader sees is unchanged. A phrase of several content words asks nothing.
- **A dictionary-form row does less than the same row met as written.** Only declared/learned rows
  whose authored method is `EXACT` or `TYPOS(n)` and that carry no RV-44 matching profile; minus
  0.1 (wider than the tie band, so an equally good written row wins); classed at most
  `DECLARED_ALIAS` (`LEARNED_ALIAS` for a learned row), never `EXACT`; the binding's
  `producer.algorithm` ends in `+lemma`. Member rows are untouched — the matcher lemmatises member
  queries itself.
- No wire change, no config.
### query-mcp, resolver — an MCP tool call reads its own caller's identity, and no one else's

Under concurrent calls an MCP door could evaluate a tool call with **no** identity (a caller who
sent a bearer was refused `missing_user_identity`) or with **another in-flight caller's** headers.
The doors stashed `Authorization` / `X-User-Id` in a thread-local from a Ktor interceptor and read
it in the tool handler. The MCP SDK runs that handler inline on the request's coroutine, but the
coroutine suspends on the way (reading the body; query-mcp's bearer check hops to
`Dispatchers.IO`) and resumes on whatever worker thread is free. That thread's slot was empty or
held a different request's headers. With row policies keyed on the caller's roles, the second case
is a wrong-identity read.

- **`ktor-configurator`** gains `McpRequestHeaders`, a coroutine context element holding one
  request's `Authorization` and `X-User-Id`, plus `Application.installMcpRequestHeaders()`, which
  runs the rest of each call's pipeline inside it. Handlers read `McpRequestHeaders.current()`.
  Outside a request both are null, so the identity gates fail closed. The element travels with the
  request's coroutine and its children, so dispatcher hops and `withTimeout` keep it. Its
  `toString` never prints a credential.
- **query-mcp** and the **resolver** door use it. `installQueryMcp` / `installResolveDoor` lose
  their `RequestContext` parameter, and the internal `mcp-identity` `RequestContext` (the
  thread-local) is removed. `IdentityGate` is unchanged.
- No wire or config change.
### llm-client + llm-gateway — a long completion on a reasoning model is no longer cut off at 2000 tokens or 15 s

A plan composer prompting a reasoning model (gpt-5-mini) failed in two ways. The client sent `max_tokens = 2000`
on every call, and on a reasoning model that budget also pays for the hidden reasoning, so a long prompt could spend
all of it and come back with nothing usable. Writing those 2000 tokens takes about 15 s, which is exactly the
gateway's chain wall-clock budget: under load the caller got `502 upstream timeout` for a call the model would have
finished.

- **`org.tatrman:llm-client`:** `LlmGatewayEndpoint` gains `maxTokens` (default `DEFAULT_MAX_TOKENS` = 2000, as before)
  and `reasoningEffort` (default null). On `complete` / `completeWithMeta` both parameters are now nullable: null means
  the endpoint's value, and a per-call value still overrides it. They are resolved in the method body, so a consumer's
  mock of the client never evaluates the endpoint. `reasoning_effort` goes on the wire only when set (blank counts as
  unset); there is never an explicit `null`. `LlmGatewayPromptExecutor` sends the Koog prompt's `params.maxTokens` when
  it has one, the endpoint's otherwise. Source-compatible: existing callers see no change.
- **llm-gateway:** the chain wall-clock budget (`retry.wallClockBudgetMs`, also the upstream request timeout) can be set
  with `LLM_GATEWAY_RETRY_WALL_CLOCK_BUDGET_MS`. Default unchanged at 15 000.
- **llm-gateway:** `reasoning_effort` is dropped for a non-reasoning model (it would 400 there), the mirror of the existing
  reasoning-model normalisation. Reasoning models receive it as sent.

### resolver — Czech grain phrases: a declared phrase matches as written, and `po` is decided by two signals

On a Czech estate, *"Tržby z tržiště v roce 2025 po měsících"* (by month) answered one total, and
the same question without diacritics failed downstream with a value-less month filter.

- **The anchor index matches a declared word by the token's surface as well as its lemma.** The
  estate declared `po měsících`; MorphoDiTa lemmatises it to `po měsíc`, so the phrase never formed
  and the bare `měsících` bound the time trigger. Lemma-form declarations match as before.
- **R3', the distributive preposition** (`frame-roles.conf` `distributive-preps`, cs: `po`). Czech
  `po` reads "per X" (GROUPING) or "after X" (FILTER). Two signals decide, for a mention that is
  neither a grounding trigger nor a member: A, the estate wrote the preposition into the declared
  phrase and no value hangs on it; B, the noun's `Number` (plural = GROUPING, singular = FILTER).
  Agreement or one voice decides; both silent keeps FILTER. When they **disagree**, the mention
  carries **both GROUPING and FILTER**, a pair no other rule produces, meaning "undecided": a
  consumer should route the question to a reader that can weigh the sentence.
- `FrameRoles.Input` gains `charEnd` (defaulted). A config without `distributive-preps` never fires
  R3'.
- No wire change.

### resolver — a place's member reading takes the words the parse adds to its name (✅UD-9, #118)

When the NER typed only part of a name as the place, the member reading covered only that part.
NameTag types `Praha` in `Tržby z tržiště pro Praha DC` and the parse hangs `DC` on it. The reading
looked up `Praha`, which can still bind the DC, but `DC` was left over as an unbound mention (a
G1), and the turn asked what „DC“ meant.

- The reading now extends rightward over the words the parse attaches to the name: a nominal whose
  head is already in the run, by `flat`, `flat:name`, `flat:foreign`, `compound`, `nmod` or `appos`.
  The run stops at the first word that fails, an anchor word, a quoted literal, or another NER
  entity. It never extends to the left.
- Where the NER already types the whole name (`Dallas DC`), nothing changes.
- No wire change.

### resolver — a place under a measure is looked up as a member of the measure's fact (✅UD-8, #118)

The member reading of a place (UD-P1) was offered only to the argument of a single-word anchor that
holds values. Two common shapes got none: a place under a **measure** (`Marketplace revenue for
Memphis DC`), because a measure holds no values, and a place under a **multi-word** anchor
(`Tržby z tržiště … pro Brno DC`), because a multi-word anchor governed nothing. The NER typed the
DC name a place, so it stayed one, with a G3. The lookup round could not help either: it only
attaches an answer to a span the domain proposed, and none was.

- A place a measure governs gets the dual reading, with the measure's declared owner (its fact) as
  the governor. Its member counts when the fact reaches the member's entity (✅UD-7), so `Marketplace
  revenue for Dallas DC` binds `warehouse.warehouse_name` through the warehouse's declared relation
  from `catalog_sales`, and `Marketplace revenue for Nashville` (a store, which that fact does not
  reach) stays a place.
- A multi-word anchor's head governs a place in the same way.
- Nothing else is proposed. A measure's other arguments and a multi-word anchor's are values of no
  governed path, as before (`revenue for books`, `v roce 2025`).
- No wire change.

### nlp — OpenTelemetry is off unless a collector is named

The front defaulted its collector to `localhost:4317` and built the log, trace and metric exporters
in every pod. Where no collector runs, which is any deployment with the chart's `telemetry` left at
its default, each exporter retried forever: an ERROR/WARNING pair every few seconds in the pod log.

- With no `OTEL_EXPORTER_OTLP_HOST` (the chart renders it only for `telemetry.enabled` with
  `telemetry.otlpHost`), the front builds no exporters and does not instrument FastAPI or httpx.
  Its request span and counters run against the OpenTelemetry API's no-ops.
- The chart now **fails the render** for `telemetry.enabled: true` without `telemetry.otlpHost`,
  instead of rendering nothing and leaving telemetry silently off.
- A deployment that sets both keys is unchanged.

### `ttr-nlp` — a MorphoDiTa token reads like UD Czech: `feats`, and the POS UD gives it

The MorphoDiTa adapter (`parse_morphodita_vertical`, which the nlp front's `option` lane uses for
Czech tokens, lemmas and POS) sent a coarse `upos` and **no `feats` at all**, so the same question
read differently on the two lanes: no `Mood=Imp` on `Zobraz`, no `PronType=Int,Rel` on `Který`, and
every numeral `NUM`. The PDT-C tag and the lemma now become UD Czech-PDT's reading, the one the
Stanza lane already gives (new module `ttrnlp.client.pdt`, `pdt_to_ud`).

- **`Token.feats` is filled** from the tag's positions (gender, animacy, number, case, person,
  tense, degree, polarity, voice, aspect, possessor) plus what the subclass implies (`VerbForm`,
  `Mood`, `NumType`, `NumForm`, `AdpType`, `Variant`, `Abbr`); `PronType`, `Poss`, `Reflex` and
  `NameType` come from the lemma and its name markers.
- **Some `upos` values change**, each to what UD Czech says: ordinals `NUM` → `ADJ`
  (`prvních`, `NumType=Ord`); quantifiers `kolik`/`několik` `NUM` → `DET`; `dvakrát` → `ADV`;
  determiners (`který`, `jaký`, `ten`, `náš`, `svůj`, `žádný`, `všechen`, `každý`) → `DET`;
  every form of `být` → `AUX`; a passive participle (`prodáno`) → `ADJ`; subordinating
  conjunctions (`že`, `kdyby`, `než`) → `SCONJ`; abbreviations (`DPH`, `atd.`) from `X` to the POS
  they stand for, with `Abbr=Yes`; `%`, `§`, `+`, `$` → `SYM`. A caller that treats `NUM` as a
  literal no longer sees `prvních` or `Kolik` as a value, the same as on the Stanza lane.
- **A numeral's value leaves its lemma**: `pět-1`5` → `pět`, `druhý`2` → `druhý` (also in
  `BatchLemmatize`, which lex-matcher lemmatizes queries with).
- Not derived, because neither the tag nor the lemma settles them: a conditional's person and
  number (`bych`), `Animacy` on `kdo`/`co`, `Style`.

Held to Stanza by a parity test on 22 live sentences: where the two engines' PDT tags agree,
`upos` agrees on every token and `feats` on all but a listed, justified set.
### resolver — an operator word the tagger tags correctly reaches the lattice (#58)

An operator word became a mention only when the tagger called it a noun (Czech `Zobraz`). The
English imperative `Show` (a verb) and the Czech count adjective `nejlepších` (an adjective) became
nothing, and in `nejlepších 10 prodejen` the `10` was looked up as a store and left a G4.

- Before span proposal, the resolver looks up the words in two slots with `Lookup`, restricted to
  `target_classes = [TARGET_CLASS_OPERATOR]`: an imperative verb (`Mood=Imp`), and an adjective
  beside a number that counts a noun (`nejlepších 10 prodejen`, `10 nejlepších prodejen`,
  `the 10 largest stores`). At most 4 words per question, concurrently, within the lookup rung's
  `budgetMs`, and not at all when the rung is off.
- A confirmed word is a mention bound to its operator (`op:show`, `op:top-n`, …), and a count
  beside a count word is that operator's argument, with no gap. A command word scopes no literal.
- A word the matcher does not confirm leaves no mention and **no gap**: a verb or an adjective is
  not an unknown noun, and asking about every command in a question would be noise. This deviates
  from #58's proposed gap on a miss.
- Only operator rows are accepted, so this path cannot bind a model object or a member (Q-20's
  over-generation guard). Across the 47 recorded frame-role questions it asks about 20 words; with
  the stdlib skills, 18 are operator words and the matcher drops the other 2.
- Needs a lex-matcher that serves `Lookup` with class filtering (the lookup rung already does), and
  one that answers within the budget. `RESOLVER_LOOKUP_BUDGET_MS` now overrides
  `resolver.lookup-budget-ms` (default 250) for an estate whose matcher is slower: on hartland a
  `Lookup` takes 300–500 ms, because lex-matcher lemmatizes each query through nlp, so every lookup
  round there is abandoned today, with or without this change.
- No wire change.

### resolver — a number that names something is a gap, not a silent grounding (#139)

A number the NER types (NameTag `cnec:n…`, Stanza `CARDINAL`) is a universal `MISC`, so no path
proposes it for a lookup, and a grounded `MISC` counted as self-sufficient. In `účet 501001` /
`account 501001` the account code therefore left with no attribution and no gap: it was lost, and
nothing asked about it.

- Such a value now gets a **G3** (`GAP_KIND_G3_UNATTRIBUTED`) when the parse shows it names
  something. Its head token carries a digit and comes **after** the noun it hangs off, with no
  preposition of its own (`account 501001`, `store 42`, `účet 501001`). It stays
  `VALUE_KIND_GROUNDED`; only the gap is new.
- Counts and thresholds are unchanged and still need nothing: a count before its noun
  (`top 10 products`, `10 nejlepších prodejen`), cs `Top 10`, `sales above 1000` (a preposition),
  an amount a verb takes, a bare number, and a spelled-out numeral. So are dates and amounts.
- The first cut (resolver 0.11.6) decided by relation (`nummod` = a count). Live, cs Stanza hangs
  the code in `Náklady na účet 501001 v roce 2025` off `účet` as `nummod`, and that code stayed
  silent. Word order is what separates the two.
- No wire change.

### resolver — a place is taken only by a member of an entity its anchor reaches (#118, ✅UD-7)

The member reading of a place or person name (UD-P1) asks two questions: the anchor's own member
vocabularies, and every member vocabulary. On a live estate the second one answered
`Stores in Paris` with a return reason ("Parts missing", a fuzzy match) and `Stores in Dallas` with a
warehouse ("Dallas DC"), and the answer took the span. Nothing was left to ask about, and the query
filtered by the wrong thing.

- A member now counts for that reading only when its entity is reached from the anchor's owner: the
  owner itself, its owning entity, or an entity that declares a relation from it (`Customers in TN`
  still binds `customer_address.state`). Other member rows are dropped before the Binder decides.
- `Stores in Paris` and `Stores in Dallas` stay places, as they were before UD-P1.
- Under a fact (`Sales in TN`), the ask is limited to the owners the fact reaches. A fact that
  reaches only one of them binds it. With no NER entity on the value, nothing changes: the ask still
  covers every owner.
- Values the NER did not type a place or a person are unchanged. No wire change.

### `ttr-nlp` — a NameTag entity ends where its last word does (#118)

`parse_nametag_conll` ended an entity at `start + len(" ".join(words))`. NameTag splits a hyphenated
name into three words (`Frýdku`, `-`, `Místku`), and an abbreviation into word and period
(`Ústí n. L.`), so the joined spelling was longer than the question and the entity's end ran into
the next word. The end is now the source position of the last word, and `text` is the source slice
(`original[char_start:char_end] == text`). An entity whose words were not all found in the source
keeps the old spelling and end. Single-spaced names are unchanged.

### resolver — a place or person name scoped to an entity is looked up as that entity's member first (#118, UD-P1)

The governed argument of a value-bearing anchor now gets a member reading even when the NER types it
a place or a person. In `Stores in TN`, `TN` is `GPE`, and `store.state` holds `TN`.

- **A member was found:** the member wins the span. The value is a `VALUE_KIND_LITERAL` finding with
  the member's attribution. There is no grounded place beside it, and no universal binding in
  `Resolution`. An ambiguity among members asks by owner (`member_of` per option). The member
  reading replaces the NER entity it was proposed over, even where the NER engine's offsets and
  the parse's tokens disagree on where the name ends.
- **No member was found:** the NER reading stands, exactly as before (`VALUE_KIND_GROUNDED`, G3).
  A hit on a declared term (a model object's alias, an operator word) is not a member: a place
  spelled like a declared term stays a place.
- **Nothing changes** for bare, unanchored and pre-modifier places (`TN`, `Nashville stores`), for
  dates and amounts, or for an argument of an operator or a measure.
- Each superseded universal is logged at INFO, with no user text:
  `seam: <type> [start,end) superseded by <origin> (<n> contenders) conversation_id=<id>`. The
  span's text is logged at DEBUG.
- No wire change.

### resolver — a coarse `MISC` entity with no CNEC code is a domain value, not a universal one (#118, UD-P0)

`UniversalClassifier` no longer types a coarse `MISC` as universal unless a code says it is a number.
This covers the label from Stanza/spaCy/LLM-emulated NER, and a NameTag entity whose tag was lost
(`cnec:` with no code).

- The name is proposed to the domain gate against every declared type, as a `cnec:o*` object always
  was. It is no longer extracted as a universal `MISC` binding.
- If it is proposed as a value and nothing binds it, the value carries a **G3** gap. Before, it was
  a grounded `MISC` with no gap at all. As a pre-modifier of an anchor (`Orion prodejny`) it joins
  the anchor's phrase instead, as any word with no entity does, and is not a value of its own.
- Numbers are unchanged: `cnec:n*`, `NUMBER`, `CARDINAL`, `ORDINAL` and `PERCENT` stay universal
  `MISC`, and so does a coarse `MISC` whose text has a digit and no letter (`501001`). An engine
  with no number label (the LLM-emulated NER) sends its numbers that way.

### resolver — a quoted literal with no trigger is looked up among its head's members (✅LP-13)

The quotes mean "this span is a value". With a `pred:` trigger the literal is a filter pattern, as
before. With **no** trigger, and attributed to a name attribute that owns a member vocabulary, it is
looked up in that vocabulary with its exact text. This is the first tier of the `lookup` rung, and it
reads MV's scope rule.

- **One match:** the literal binds. It becomes a LITERAL value with a member binding
  (`<attribute>#<id>`) on the same quoted span, and it keeps its `verbatim_text`.
- **Several matches:** G2 on the value, and the door asks.
- **No match, no vocabulary, or no answer from the matcher:** the VERBATIM value stays, with
  `pred:contains`. Nothing gets worse than it was.

**Wire (additive).** `ValueFinding.predicate_implied = 9` is true when `predicate_ref` carries §2.2's
default because the question named no predicate. `verbatim_text` is now also set on a LITERAL value
that a quoted lookup bound, and the re-gate refuses hypotheses on any value that carries it.

### `resolver.v1` — quoted literals, corrected (LP review-103)

What a consumer of the lattice will notice:

- **`ValueFinding.predicate_ref` is now set whenever a VERBATIM value is attributed.** With no trigger in
  the question, the resolver writes §2.2's default itself: `pred:equals` when the literal landed on the
  head's code, and `pred:contains` for its name or for an attribute the user named. Absent now means only
  "headless" (G3), where there is no facet to default from. Consumers no longer have to guess the facet
  from the literal's shape (closes ⚑LPQ-7). A blank `predicate_ref` from an older resolver still means
  "default".
- **Three more predicate refs can arrive:** `pred:not_starts_with`, `pred:not_ends_with` and
  `pred:not_equals`. They come from negated slice forms (*nezačínající na*, *not starting with*) and
  from a negator right before a trigger (*do not start with*). A consumer that does not know a ref must
  refuse it, as it already does.
- **A predicate form fires only when the question contains the whole form.** A fragment such as *named*
  (of *named exactly*) or *s názvem* (of *s názvem přesně*) no longer fires `equals`. Windows are now up
  to three words wide, the widest form ttr-lexicon's RG-LEX-032 admits.
- **The attribution window is measured edge to edge**, from the literal's delimiter to the nearest word
  of the mention. A head on the left wins, and one on the right is used only when there is none on the
  left. Predicates are taken from the left only. A mention bound to an **attribute** is its own answer
  (*s názvem "Valmy"* → the name attribute).
- **The code test is the head's pattern OR the fallback shape.** The fallback still needs a digit, except
  under a head that declares a code and no name.
- Words inside quotes are never mentions, and a phrase is cut at a literal rather than dropped.
- A target class this build has no constant for (a newer matcher) is carried through as its number and
  is never attributable, instead of failing the whole resolve.
- Literal spans are in the parse's code-point offsets, like every other span in the lattice. U+0085
  opens and closes a literal, as the shared corpus's fixture 29 pins.
### resolver — a value governed by an entity is looked up in that entity's member vocabularies (MV-T3)

The registry now learns every member vocabulary from the compiled lexicon archive
(`ttr-lexicon-compiled/v5`). A value governed by an anchor is looked up where that anchor's values
live.

**Behaviour**

- **Registry.** Every indexed attribute becomes a registry type, whether or not it has lexicon terms.
  Its category is its own ref, its owner is its entity, and it has no anchors. Before, an attribute
  without terms was absent from the registry. No question could reach its vocabulary except the
  cross-category lookup round, which attributed the value to every attribute holding it.
- **Governed lookup.** A value governed by an anchor (`stores in TN`) is gated to the anchor's own
  categories plus its entity's member vocabularies (`store.state`, `store.store_name`). Nothing else is
  added: `TN` under `stores` is not looked up in `customer_address.state`. The same rule scopes the
  anchored lookup round and `resolve.gate:v1`.
- **Re-gate.** A hypothesis naming an entity is confirmed by a member of that entity's own
  vocabularies (`…Account.code#501001` confirms `…Account`). A member of another entity's vocabulary
  still contradicts it.
- **Entity names.** A member binding's and a member option's `entity_type_ref` is now the owning
  entity (`er.entity.store`), not the attribute. `Option.member_of` still names the attribute, and the
  resume token now SIGNS it, so a resumed pin keeps its attribute. `Domain.member_of` carries it on the
  binding (fresh and resumed). `Binding.ref` is `<attribute>#<value>` and `Attribution.attribute_ref` is
  the attribute.
- **Member identity is (vocabulary, value).** Two rows are one answer only when both the category and
  the id agree. The same value in `store.state` and `warehouse.state` is two readings (the id alone
  used to merge them), and an option's id is `M:<category>#<value>`.
- **Unchanged.** A value whose governor owns no member vocabulary (`customers in TN`) is still found by
  the open lookup and decided by the governor's declared relations, as before. A v4 archive gets exactly
  the pre-MV answer.

**Wire.**
- `resolver.v1.EntityType.member_vocabulary = 10` (**additive**): the per-request registry override
  can mark a type as a member vocabulary, as the archive does.
- `resolver.v1.Domain.member_of = 6` (**additive**): the attribute a member binding is a value of.
- ⚠ A member option's resume token carries `memberOf`. A resolver older than this release refuses such
  a token (RG-RES-002) during a rolling deploy, and the user asks again. Other tokens are unchanged
  byte for byte.

### lex-matcher — member vocabularies are loaded from Veles, keyed by attribute (MV-T2)

The `metadata` loader (`FUZZY_LOADER_SOURCE=metadata`) now reads Veles' `ListMemberVocabularies`
instead of walking fuzzy-tagged columns and composing `SELECT pk, col FROM table`.

**Behaviour**

- **Categories.** One category per member vocabulary, named by the attribute's ref
  (`er.<ns>.<entity>.<attribute>`, or `db.<ns>.<table>.<column>` on a db-only estate). Two entities over
  one table are two categories, and a view- or query-backed entity reads its own population.
  ⚠ Category names change from the column form (`db.dbo.store.s_state`) to the attribute form
  (`er.entity.store.state`) for every estate that indexed an ER attribute.
- **Read plans.** Each vocabulary's rows come from the read plan Veles rendered for the warehouse's
  dialect. The loader always sends that dialect (`POSTGRESQL` / `MSSQL`) and composes no SQL of its own,
  alias tables aside. A plan always runs as a query, including one that opens with `WITH` or `(`.
- **Members are values.** A vocabulary's candidates are its attribute's DISTINCT values, and a
  candidate's id is the value as the warehouse stores it. The read plan returns one row per entity row,
  so three stores in Tennessee used to be three `TN` candidates with three keys. ⚠ `candidate_id`
  (and so `resolved_id` and the member half of `Binding.ref`) changes from the entity's key to the
  value. That id is what a consumer compares the attribute against, so a key there filtered
  `state = '7'`. `GetStatus` sizes count values.
- **Match methods.** Every member row carries its vocabulary's match method, so the dispatcher holds an
  `EXACT` code to exact equality (`tn` finds `TN`; `tx` does not). Before, member rows carried no method
  and every one was matched partially. A method the matcher does not know is matched `EXACT`, with a
  WARN.
- **`GetStatus`.**
  - `CategoryStatus.match_method = 5` (**additive**) shows each member category's method.
  - Warnings carry Veles' own diagnostics for vocabularies it could not plan: `RG-FUZ-001` (no single
    key) and `RG-FUZ-003` (no read plan).
  - New `RG-FUZ-004`: there is no listing at all. Causes are a Veles older than member vocabularies
    (UNIMPLEMENTED), a model that is not loaded yet, or a transport failure. The previous load keeps
    serving; a not-ready Veles no longer wipes the member layer. Before any listing, the service still
    comes up: it is ready, it serves its declared lexicon and overlay, and it retries the listing after
    5 s, doubling up to the refresh interval. The warning says no member vocabulary has loaded yet.
  - A vocabulary that is listed but unreadable this time keeps its previous rows. That covers no read
    plan (a query-backed entity in Veles' parse window) and a read plan the warehouse refused. Only a
    vocabulary Veles stops listing leaves the layer.
- **`member_index_versions`.** Now folds the read plan's identity (plan, key, method) into the content
  hash. A changed plan moves a category's version even when it reads the same rows, and changed rows
  still move it. An unrelated model edit does not move it: Veles' own item version hashes the model
  version too, which is why it is not the one folded in.
- **Matching.** A member row is held to its own method but takes part in neither `method_override` (a
  lookup round's override applies to declared terms only) nor the uniqueness margin (two near-identical
  values are a clarification, not a veto). An `EXACT` or `TYPOS(n)` vocabulary is scored with the same
  headroom a declared term gets, so an exact value ranked just past the limit is still found. A
  cross-category lookup reports each member's own category, where it used to report `unknown`.
- **Refresh.** One refresh at a time: `POST /refresh` waits for a scheduled refresh in flight.
- **NULL rows.** A row with a NULL key or value is skipped. Before, one NULL lost the whole category.

**Config and metrics**

- `fuzzy.metadata.schema` / `FUZZY_METADATA_SCHEMA` are removed.
- `FUZZY_METADATA_NAMESPACE` now guards the attribute's namespace.
- `fuzzy_loader_skipped_total{no_pk|composite_pk|…}` is replaced by
  `member_vocabulary_skipped_total{reason}`, with reasons `no_key`, `no_read_plan`, `wrong_source`,
  `sql_failed` and `alias_sql_failed`.
- The static catalog (`fuzzy-catalog.json`) gains an optional `methods` map. A member category it does
  not name is `EXACT`.

**Release together with Veles (MV-T1).** A Veles without `ListMemberVocabularies` leaves this loader on
its previous load (`RG-FUZ-004`). A pre-MV lex-matcher against an MV Veles would index `EXACT` carriers
with no method, i.e. partially.

### `meta.v1` — member vocabularies (MV-T1): `ListMemberVocabularies`, and `SearchHints.indexed`

A member vocabulary is the set of values one attribute takes over its entity's population, indexed for
matching. Until now the lex-matcher built these itself: it listed "fuzzy columns" and composed its own
SQL per physical column. So two entities over one table shared one index, and a view- or query-backed
entity was indexed over its whole base table. Veles now publishes one vocabulary per indexed
**attribute**, together with the read plan the translator renders from the entity.

**Wire (additive)**

- `VelesService.ListMemberVocabularies` returns `MemberVocabulary` items, one per carrier with a member
  vocabulary, ordered by `category` and paged by it. Each item carries:
  - `category`: the attribute's dotted qname, byte-equal to its compiled-lexicon target ref;
  - `attribute` and `entity` (its owner), plus `key_attribute`;
  - `read_sql`: `SELECT <key>, <value> … GROUP BY … ORDER BY <key>` rendered for the request's `dialect`
    (a `translate.v1.SqlDialect` value name);
  - `match_method`, `version` (SHA-256 over model version, `read_sql`, key and method), and `diagnostics`.
- `SearchHints.indexed = 8` and `match_method = 9`. `fuzzy = 6` now means "the match method is partial"
  (TYPOS/TOKENS). For every carrier that does not author both a method and the deprecated boolean, it
  reads the same as before.
- `ListObjectsRequest.indexed_only = 14`. `fuzzy_only = 12` is its deprecated alias for one release,
  and one WARN per process is logged when it is used. ⚠ `method: EXACT` carriers are now indexed and are
  therefore listed.
- Diagnostics: `RG-FUZ-001` is reworded from "fuzzy column" to "member vocabulary". New `RG-FUZ-003`
  (WARNING) means a vocabulary has no read plan, and names why: an expression-mapped attribute, an owner
  outside the translator's default namespace, or the translator's own error.

**How `read_sql` is rendered.** Veles renders it through `SnapshotModelHandle` over its own
`GetSnapshot`. That is the exact adapter the translate service builds for every ER query, so an index
reads an entity the way a query over it does. The adapter moved from `services/translate` into the new
`shared/libs/kotlin/translate-snapshot` for this reason.
- A query-backed entity renders over its saved query once that query has parsed (#112). The listing is
  cached per `GetSnapshot` ETag, so it follows the parse instead of freezing the first answer.
- Two carriers are listed with `RG-FUZ-003` rather than read some other way, because a query could not
  read them by name either: an expression-mapped attribute (the translator's ER catalog has no
  expressions; the rest of its entity renders, #113), and a carrier whose owner lives outside
  `er.entity` / `db.dbo`, the one namespace per schema the translator resolves an unqualified name in.
- A carrier that is its entity's own key (a code entity keyed by its code) renders as two columns, the
  second aliased.

**Consumers:** built on `org.tatrman:*:0.13.6`, where `SearchHints.indexed` + `matchMethod` split the old
`fuzzy` bit.

### `meta.v1` GetSnapshot — the snapshot carries every parsed query's plan, and its ETag moves while they land (#112)

An ER entity mapped to a saved query (`binding: { target: { query: … } }`, the shape a
row-filtered entity is expanded into) could not be queried in the ER lane at all: the translate
service builds its model from `GetSnapshot`, and the snapshot never set
`QueryDetail.canonical_form`, so the entity expanded into an empty plan and every query over it
failed with `sql_unparse_failed: PlanNode case 'NODE_NOT_SET'`.

**Behaviour**

- `GetSnapshot` sets `QueryDetail.canonical_form` for every query the parse worker has parsed —
  the plan `GetQuery(include_canonical_form)` returns.
- The plans land *after* a model swap, so `GetSnapshotResponse.etag` is now
  `<ModelVersion.value>.q<n>` while Veles tracks live parse state, and moves as they land. A
  consumer that polled during the parse window gets the complete snapshot on its next conditional
  read instead of keeping the plan-less one until the model next changes. It settles once parsing
  is done. Without a live parse state (fixture boots) it stays the bare version.
- A plan is only ever served for the model it was parsed against. Right after a model swap, until
  parsing for the new model starts, a saved query is reported PENDING with no plan, where it used to
  carry the previous model's. A late parse job from the previous model can no longer overwrite the
  current result either.
- **The ETag is no longer the model version.** It never was a documented one to rely on, but the
  proto comment said so: read the version from `snapshot.model.version` or
  `GetStatus.model_version`. `validate` did read it as the version; it now reads `GetStatus`
  (which also stops it shipping the whole model per `Validate`).

### translate — an expression-mapped attribute no longer makes its entity unqueryable (#113)

An ER attribute may be mapped to an expression instead of a column
(`target: { expression: "…" }`). The translate service kept such an attribute in its entity's
ER catalog, although nothing can compute it — the translator's `ModelHandle` has no way to carry
an expression. So it rode along in every scan of the entity, the physical table was asked for a
column that does not exist, and **every** ER query over the entity failed with
`sql_unparse_failed: field [<attr>] not found`, including queries that never named it.

**Behaviour**

- The snapshot adapter (`SnapshotModelHandle`) leaves out of the ER catalog every attribute whose
  `er2db_attribute` mapping names no column. The rest of the entity is queryable again.
- A query that names the expression attribute itself fails as an unknown column, at
  validation. Querying expression attributes needs translator support and is not part of this
  change.
- An attribute with no mapping at all is unchanged: it still reads the column of the same name.

### `query.v1` / `validate.v1` — a caller-stated row window, a ceiling, and a warning when the cap binds

`validate` caps every answer at `default-top-n` rows by injecting a `LIMIT`, and the cap was a
hard ceiling a caller could only lower: `effectiveCap = min(requested, default)`. It also said
nothing when it applied, so a capped answer and a complete one looked the same to the caller —
and there was no way to ask for the next page.

**Wire (additive — no message changed meaning)**

- `RunRequest.row_window` (`RowWindow {limit, offset}`) — the rows the caller wants. `query`
  puts it on the plan as the root `LimitOffsetNode` and forwards `limit` as
  `ValidationOptions.default_top_n`. Unset is exactly the old behaviour. Paging over it is only
  sound for an answer with a **total** order (an `ORDER BY` ending in a unique column).
- `ValidationOptions.default_top_n` is documented as what it always was in practice: the rows
  the caller *asked for* (0 = unstated).

**Behaviour**

- `validate` gains **`max-top-n`** (`VALIDATE_MAX_TOP_N`) beside `default-top-n`:
  `cap = min(requested > 0 ? requested : default-top-n, max-top-n)`. **Unset, `max-top-n` equals
  `default-top-n`** — the old rule, unchanged for every deployment that does not set it.
  `/status` reports both.
- `validate` raises a **`top_n_applied` WARNING** when the cap bounds a plan below what was asked
  (a limit injected where the caller stated none, or one lowered), naming the cap and the request.
- `query` passes that warning on **on the last `ResultBatch`, and only when the answer reached the
  cap** — the validator sees the plan, not the data, so a 5-row answer under a 200-row cap is
  complete and says nothing. A full page carrying `top_n_applied` means the estate's ceiling, not
  the end of the data.
- `query` refuses a negative `limit`/`offset` in-band with `invalid_row_window`.

### `resolver.v1` — mention homonymy: slots, declared equivalence (MH-P1)

One word claimed by two objects — a dimension and the fact a channel vocabulary is
pinned to — used to reach the Binder as two unrelated identities in one tie band and
leave as a clarification. It now gets decided from the sentence's syntax and the
model's declared relations, and refuses only when the declarations say the two
readings differ.

**Wire (additive, J-v2 — no message changed meaning)**

- `EntityType.reached_from` (`repeated Reach {fact_ref, mandatory}`) — the facts with
  a declared relation TO this ref, with the to-side lower bound. Supplied by both
  channels: the per-request registry override, and the compiled lexicon archive's
  `targets[ref].reachedFrom` at schema `ttr-lexicon-compiled/v3`.
- `Binding.equivalents` (`repeated EquivalentReading {ref, rule}`) — a reading the
  Binder proved **equal by declaration** to this binding and suppressed
  (`rule = "reach-equal"`). Disclosure, not a second binding: surface it, do not
  re-plan on it. Two readings can be declared-equal and still differ on dirty data.
- `Option.object_kind` — a clarification option's species, so a residual question can
  be worded *"the stores (a dimension), or the Stores channel (sales)?"*.

**Behaviour**

- A tie between candidates of **different** mention kinds is decided by the syntactic
  slot (count head · group-by · governed value · filter under a measure head ·
  coordination). A **same-kind** tie is genuine homonymy and still refuses.
- A `{dimension, fact}` tie collapses to the dimension when the model declares that
  every row of the fact the clause is about carries that dimension — and is forced to
  a clarification when the key is nullable, because then the two readings select
  different rows.
- Nothing else moves: the frozen frame-role corpora and the four hero lattice goldens
  are unchanged.

**Compatibility.** Every input is defaulted and absent-tolerant, so an estate that
declared nothing behaves exactly as before: a pre-v3 archive, a registry with no
`object_kind`, a `frame-roles.conf` with no `count-heads`, a re-gate with no parse —
each leaves both rules inert.

⚠ **"No reader gate" is a fact about the FIELD, not about every estate.** The v2 → v3
crossing needs none — `reachedFrom` is a defaulted field inside `targets`, so a v2
archive decodes in a v3 reader and a v3 archive is read by a v2 reader as a v2 one.
An estate still on **v1** is a different crossing: v1 → v3 adds the `targets` map
itself, which is the v1 → v2 step, and that one **does** carry the mention-facet
reader gate (readers before producers). Such an estate must either take the v2 step
first or carry that gate with its v3 rebuild — check the archive's `schemaVersion`
before rebuilding, not the resolver's version.

**Config.** `frame-roles.conf` gains `count-heads` beside the two prep tables. A file
written before this release loads unchanged and never fires the count slot.

**Requires** the tatrman toolchain at `0.13.3` (`ttr-lexicon` `Reach` +
`TargetFacts.reachedFrom`). ⚠ That cut also makes `ttr-metadata` parse a relation's
authored `cardinality:`, which the file loader previously hardcoded to
`(0, -1, 0, -1)` — any reader of a loaded `Relation.cardinality` now gets real
numbers where it used to get zeros.

Detail: [`docs/resolver-slots-and-equivalence.md`](docs/resolver-slots-and-equivalence.md).

### `ttr-nlp` 0.1.0 — the first wheel (NLS-P0…P4)

The NLP suite as a library: an annotation model, a JAPE-class rule engine,
gazetteers, the pack loader and validator, and the clients. Apache-2.0, imported
as `ttrnlp`.

**In this release**

- **Annotation model** — engine JSON → a pinned gatenlp `Document`
  (`gatenlp==1.0.8`, an exact pin: the compiler targets PAMPAC internals). One
  annotation per (type, span); duplicates are dropped and counted rather than
  stacked.
- **The rule DSL** — YAML with JAPE's vocabulary (phases, `input:` visibility,
  the five control styles, priorities, bindings), a JSON Schema, cross-checks,
  and a compiler onto PAMPAC. The right-hand side is `add` / `update` over a
  closed set of getters: **no code in a pack, ever**.
- **The JAPE-exact executor** — `appelt` tie-broken longest → priority → file
  order, plus `brill` / `all` / `first` / `once`. 35 conformance cases.
- **Gazetteers** — one YAML file per list, four matching modes (`lemma`, `ci`,
  `fold-diacritics`, `exact`), multi-token terms, longest-match, provenance on
  every `Lookup`. **No scoring** (NL-17) — approximate matching stays world-side.
- **Pack loading** — fail-all-or-nothing over directories, files and `http(s)`
  URLs; an immutable snapshot with a content-keyed `state_id`.
- **`ttr-nlp validate`** — the CLI, running the same code path as the service's
  boot load and `ReloadPacks`. `--model` adds the query/parameter cross-check.
- **`Document ⇄ proto`** — the `org.tatrman.nlp.v1` annotation surface, with the
  output filters.
- **`NlpClient`** — an async gRPC client whose `run_pipeline` returns a
  `Document`, not a wire message.
- **`ttrnlp.client.backends`** — the HTTP engine-adapter clients (moved here from
  `services/nlp` at NLS-P3.3).

**Not in this release**

- Czech morphology (`ttrnlp.morph`) — NLS-P7…P9.
- Anything trained on the CAC corpus — post-v1 by ruling (⚑GXP-D5).
- Rule-pack and list **content**: never part of the suite (NL-17). Each world
  maintains its own.

**Extras.** `[grpc]` for the client and the serializer, `[http]` for the backend
adapters. The core install is deliberately model-free — `gatenlp`, `pydantic`,
`pyyaml`, `jsonschema` and nothing else — which is what lets the rule engine run
in-process inside the engine-free `nlp` front.

### `org.tatrman.nlp.v1` — the pipeline surface (NLS-P3.1)

**Additive only**: 155 insertions, no existing field number, name or type
touched. `services/nlp/tests/test_contract_shapes.py` freezes every message's
fields as literals, so a renumbering has to be written down to pass.

- **New rpcs** — `RunPipeline` (run a named pipeline, get an annotated document),
  `ReloadPacks` (re-read the configured pack sources; sources never come from the
  request), `ReportToken` (the LM queue sink's front door — answers
  `accepted=false` until NLS-P9 wires it).
- **New messages** — `FeatureValue` / `FeatureValueList` / `Annotation` /
  `AnnotationSet` / `AnnotatedDocument`; `RunPipelineRequest` / `Response` /
  `PhaseTrace`; `ReloadPacksRequest` / `Response` / `PackDiagnostic`;
  `PipelineInfo` / `PackState`; `ReportTokenRequest` / `Response`.
- **`StatusResponse` gains fields 3–5** — `lane`, `pipelines`, `pack_state`.
  Fields 1–2 are untouched.

`Analyze`, `BatchLemmatize` and `GetStatus` request/response shapes are
byte-untouched. Themis, Echo and kantheon need no change.

### `services/nlp` — lanes and the pipeline surface (NLS-P3.2)

Deployment-visible, so it is here even though the image is not a published
artifact.

- **`lane: default | option` (NL-4).** `default` is Stanza + spaCy only — anyone
  may run it. `option` adds the UFAL stack, whose licence is a per-deployment
  decision (NL-5). Set it with `NLP_LANE` or the chart's `lane` value.
- **⚠ `config.yaml`'s `op_routing` is now the DEFAULT-lane table.** The Czech
  MorphoDiTa/NameTag routing moved verbatim into `lane_overrides.option`. **A
  deployment that wants today's behaviour must set `lane: option`.** Leaving it
  at `default` is a working service with no Czech NER: cs `NER` gets no
  `GetStatus` capability row, responses carry `NLS-NLP-011`, and every other
  phase still runs (NL-14).
- **New config sections** — `packs.sources`, `lists.sources`, `pipelines`. All
  optional; a front with no packs serves `Analyze` exactly as before.
- **New chart values** — `lane`, `packs.configMapName` / `mountPath`,
  `lists.configMapName` / `mountPath`. The mounts are off unless a configmap is
  named, so a chart that has never heard of a rule pack renders byte-identically.
- **New diagnostics** — `NLS-NLP-011` (op unrouted in the active lane),
  `NLS-PACK-010` (reload refused), `LM-MORPH-007` (token report not sunk).

- **platform-question 0.11.0 — the external workflow task contract (OL W6·S3).**
  `connectors/platform-question` publishes the read-only `/automation/query` and
  `/automation/check` interface, a configuration JSON Schema with examples, English
  and Czech Camunda 7 element templates, and one generic BPMN sample. CI validates
  both templates against the vendored official Camunda schema and all 11 examples
  (four valid, seven invalid, with expected failure reasons). Templates preserve
  non-round-tripping BigDecimal values through built-in Java Object serialization
  (HTTP JSON unchanged), fail missing engine properties as incidents, and protect
  reserved answer variables. Row prefixes and column selections are constrained.
  Tag `platform-question/v0.11.0` runs `platform-question.yml` to build the folder
  archive, test it unpacked, and publish the GitHub release; the image lane excludes it.
  This release contains the contract and template; the bridge follows separately.

- **n8n-nodes-tatrman 0.1.1 — the n8n nodes move to `ttr-server` (OL W6·S1).**
  `connectors/n8n-nodes-tatrman` arrives from `kantheon` with its history (freeze commit
  `9b886085`); nodes, credential and behaviour are unchanged from 0.1.0. The package is now
  Apache-2.0, its `homepage` and `repository` point here, and it is a standalone pnpm project with
  its own lockfile (the same resolved versions). `n8n-nodes.yml` runs the same checks; the tag
  `n8n-nodes-tatrman/v0.1.1` publishes `@collite/n8n-nodes-tatrman@0.1.1` to GitHub Packages and
  `ghcr.io/collite/n8n-tatrman:2.44.6-0.1.1`; the image lane excludes it.
- **`metadata` and `charon`: the images are published for `linux/arm64` as well as `linux/amd64`**, from their next
  releases on.

## chrono 0.11.32 — 2026-11-12

- **chrono — calendar-year ranges (TS S0.5).** Ground reads `2024-2025`, `2024–2025`, `od 2024 do 2025`
  and `from 2024 to 2025` as `[2024-01-01, 2026-01-01)`, including both years; Scan returns one complete
  range with UTF-16 offsets, including `v letech`, `od roku` and `for the years` frames. Supported separators also
  include em dash, `až/az`, `until` and `through`. Sentence punctuation is allowed; numeric continuations stay guarded.
  Descending and abbreviated ranges stay unread without partial Scan years; numeric dates, amounts and independent
  sibling spans retain their readings. Fiscal/season-qualified ranges, fiscal slash years and quarter ranges gain
  no reading. No period code: a date column gets datetime bounds; no date role
  gets `values {start, end}` and blank SQL.

- Internal producer cut from reviewed `cc62a65989744f6e5503c56ad47eff1e44c9ac62`
  (S0.5, [#389](https://github.com/Collite/ttr-server/pull/389), review-248 re-review 1 PASS;
  merged as `5e061fa4`). The immutable source tag is `chrono/v0.11.32`. Grounding-mcp files
  did not change in S0.5, so its image remains 0.11.31. No shared library cut or cluster roll.
  Source, release run, digest and clean-resolution checks are recorded in
  [PUBLISHING.md](./PUBLISHING.md#ts-s06-internal-year-range-release--chrono-01132-2026-11-12).

## server-libs 0.11.36 · chrono 0.11.31 · grounding-mcp 0.11.31 — 2026-11-08

- `server-libs/v0.11.36` publishes `org.tatrman:server-proto:0.11.36` with the additive
  `GroundingService.Scan` RPC and its messages. `chrono/v0.11.31` and
  `grounding-mcp/v0.11.31` ship the time-span scanner, reviewed recognition repairs,
  and the `scan_time` tool from ttr-server#380. Consumers can resolve the library
  from GitHub Packages and both images from GHCR. Source, digests and clean bp-dsk
  resolution checks are recorded in [PUBLISHING.md](./PUBLISHING.md#ts-p0-internal-release--2026-11-08).
  Consumer adoption and cluster rolls follow in later TS stages.

- `server-proto` 0.11.36 brings `ttr-plan-proto` 0.14.1; `server-proto` 0.12.4 brought 0.13.0.
- `Ground` keeps its wire shape, but its answers change in this release as the entries below describe.

- **chrono / grounding-mcp — S0.3 review-230 repairs.** Dates such as `15/3/2025` and `Mar-2025` keep their original
  readings. Month ranges and months bounding fiscal years are left unread. One contextual month helper serves
  recognition, conversation anchors and scanner blanking, including joined tokens and possessives. Month pairs
  join across any punctuation (including abbreviation dots, `&` and `+`) or one joining word. Scan returns
  only time words and phrase glue, leaves a different grain noun outside, and suppresses a phrase only when it is
  linked to the conflicting phrase. It reads at most 128 tokens and returns WARNING `text_too_long` with prefix
  spans; window checks visit their own sub-windows. Czech calendar weeks read again;
  conversation slots are preserved. A short number after a yearless period keeps it unread: `Q2 25` and
  `Q2 10 stores` both fail closed. `scan_time` preserves warnings, reports chrono ERRORs as tool errors and
  rejects blank text; invalid scans count as `spans="error"`. An ordinal day beside a month stays in its date
  span ("March 15th 2025").

- **chrono — `Scan`: the time phrases of a question, by chrono's own rules (TS-P0 S0.3).** The new RPC returns one
  `TimeSpan` per time phrase — UTF-16 offsets into the text as sent, the text, `DATE_TIME`, a confidence and the trigger
  (the slice term, else the kind of period read). Every window of up to seven tokens is read as `Ground` reads a span;
  a span keeps none of its idle words („za minulý měsíc“ → „minulý měsíc“), the longest wins, and a phrase that names
  no one period gives no part of it ("next Q2", "excluding Q4" give no "Q2" / "Q4"; „leden až březen 2025“ gives
  neither month), while periods side by side that are each whole give each ("Q2 2025 vs Q2 2024"). A six-digit
  document number, an amount ("more than 2000 units") and words that only look like months (*zařízení*, "Jan Novák",
  "may we see") are no spans; a bare four-digit year is. No reference date: no spans and an `ERROR` message
  `reference_required`. Never the LLM fallback. Metrics `chrono_scan_total{spans}`, `chrono_scan_latency_ms`.
  grounding-mcp exposes it as `scan_time` (capability `grounding.time.scan:v1`): `{spans: [{start, end, text, kind,
  confidence, trigger}], messages}`, every field printed. Nothing consumes it yet (TS-P1).

- **proto — `GroundingService.Scan` finds the time phrases in a text (TS-P0 S0.3).** Additive: `rpc Scan(ScanRequest)
  returns (ScanResponse)`; `ScanRequest { text = 1; context = 2; package = 3 }`, `ScanResponse { repeated TimeSpan
  spans = 1; repeated ResponseMessage messages = 2 }`, `TimeSpan { start = 1; end = 2; text = 3; kind = 4; confidence
  = 5; trigger = 6 }` — offsets are UTF-16 code units into the text as sent, end exclusive. chrono implements it; geo
  and money answer `UNIMPLEMENTED`. `Ground` and `GetStatus` are unchanged.

- **chrono — „posledních N dní“ / "last N days" is exactly N days (A-TS-1).** The window ends with the reference
  day: `[reference − N + 1 day, reference + 1 day)`. It used to start one day earlier, N + 1 days in all ("last 7
  days" on a Sunday counted that Sunday twice); "the last N months" likewise starts the day after the same date N
  months back. The trailing option of „poslední měsíc / týden / rok“ is the same 30 / 7 / 365 days, and its label
  names that count.

- **chrono — a period code meets a period table only in the table's own grain.** A quarter (`yyyyQn`) or a
  half-year against a monthly period table — the usual one, and the default `code_format` — was joined or
  code-filtered as `ap.period = '2026Q2'` and matched no row; "last quarter" did since Q-18. It now takes datetime
  bounds when the fact has a date column, and `values` (`p` = the canonical code) when it has none. A month against a
  quarterly table takes the `period_start`/`period_end` functions instead of the join. A table whose `code_format`
  names no grain chrono reads (`yyyy`, `yyyyMMdd`, `yyyy-ww`) fits no code: a month against a `yyyy` table used to
  join as `ap.period = '2026'`, the whole year's rows. The functions always get the canonical `yyyyMM` code.

- **chrono — the time phrases the regexes outside it missed are read by its own rules (TS-6).** New: half-years
  („1. pololetí 2026“, „druhé pololetí“, "H1 2026", "the first half of 2026"; `PERIOD`, code `yyyyHn`, datetime
  bounds or `values`); quarters by number („2. čtvrtletí 2026“, „třetí kvartál“, "Q2",
  "the second quarter of 2025"; `yyyyQn`), the last quarter of a year as its fourth ("the last quarter of the year",
  "… of the previous year", „poslední čtvrtletí loňského roku“; it used to be the quarter before the reference's), and
  the word *kvartál*; *uplynulý* / "past" (the period before the reference's); year to date („od začátku roku“, „letos dosud“, "year to date", "YTD": 1 January through the reference
  day; „… do dneška“ / „… do současnosti“ / "… as of today" / "… so far" the same, „… do března“ / "… through September"
  / "… by end of March" to the end of that month, any other ending that names a time not read; a breakdown — "year to
  date by region", "YTD by month" — is no ending, nor is „do“ / "to" before a place: „vývoz od začátku roku do
  Německa“, "exports year to date to Germany"; in a year other than the reference's — „od začátku roku 2025“, "YTD
  last year", „loni od začátku roku“ — it is that year, read by the year rules as before, and "YTD last year through
  March" runs to the end of March 2025). A quarter, half or last month in a year chrono cannot read is not read: a year it reads nowhere —
  "Q2 next year", "the last quarter of next year", "Q2 a year ago", "Q1 every year", „2. čtvrtletí příštího roku“,
  „každé 2. čtvrtletí“ —, a year named by a word chrono does not read ("the second quarter of the contract year",
  "Q2 of the same year"), or a year in digits no pattern places ("Q2 for 2025", "Q2 sales 2025"; so "Q2 for 2000
  customers" is not read either), where it would land in the reference's year; nor is year to date in one ("YTD next
  year"), nor a quarter an earlier question names in one. Nor is a yearless one in a span that says anything else
  about a year — a year noun or adverb ("Q2 in previous years", "Q2 annually", "Q2 by year", „2. čtvrtletí o rok
  dříve“), a two-digit year ("Q2 FY25", "Q2 '25", "YTD FY25") or a relative word before it ("next Q2", "last Q4",
  „minulé 2. čtvrtletí“) — nor one with a plural noun („ve 2. čtvrtletích“): only a neutral frame ("of the fiscal
  year", „kalendářního roku“, "year over year") lets it take the conversation's or the reference's year. A year that
  stands only after a bound word is a range's start or end, not the period's year: "Q2 since 2020", „2. čtvrtletí od
  roku 2020“, "Q2 until 2025", "Q2 since last year" are not read (they used to be that year's Q2); "since 2020" alone
  is still 2020. Nor is a quarter or half that a range or exclusion word governs — a bound or the part left out, not
  the period: "excluding Q4", "in 2025 excluding Q4", „v roce 2025 do 3. čtvrtletí“, "sales since Q2", „kromě 4.
  čtvrtletí“, "Q2 onwards", "fiscal year 2025 excluding Q4" (it used to be that quarter, or for the fiscal year the
  whole year); "sales from Q2" is still Q2. The rules older than TS — month names, dates, relative words, a bare
  or fiscal year — likewise read only a span that names one period: „leden až březen 2025“ (it used to be January),
  „březen a duben 2025“, "March 2024 vs March 2025", "March vs last year", „minulý a tento měsíc“, "this quarter and
  last month", "today and yesterday", "fiscal year 2025 vs 2024" are not read, nor is a month in a year chrono reads
  nowhere ("March next year", „v březnu příštího roku“ — it used to be this year's March); "December of fiscal year
  2025" is December 2025, where it used to be the whole fiscal year. A week is read only with its own scope word
  before it: "last month by week", „minulý měsíc po týdnech“ and "this year by week" are last month and this year
  (they used to be a week), and "the week before last" is not read (it used to be last week). Year to date with today
  before it („dodnes od začátku roku“) is year to date; from the start of another year („od začátku loňského roku“,
  "since the start of last year") is not read, where it used to be that whole year. A quarter or half of a fiscal year ("Q4 of fiscal year 2025", "the
  second half of fiscal year 2025") is that quarter or half, as "Q4 FY2025" is; it used to be the whole fiscal year. A yearless quarter or half reads as a yearless month: the conversation's year, else the reference's, and it
  asks this year vs last when it is later than the reference's. **„poslední měsíc / týden / rok“ and "the last month"
  now ask** (`AWAITING_CLARIFICATION`, option ids `trailing` — the last 30 / 7 / 365 days — and `calendar` — the period
  before; the singular only, so not „poslední měsíce“), where they used to be unread (or, with a slice trigger, the current
  month). The last month of a year is its December and the last half its second ("the last month of last year" →
  202512, „poslední pololetí loňského roku“ → 2025H2, "the second half of last year" → 2025H2, where it used to be the
  whole year); a yearless one reads as "December" or "H2" does, and asks the same way. Any other last week or month
  of a larger period ("the last week of the year", "the last week in October", "the last month of Q3 2025",
  „poslední týden v měsíci“, „poslední měsíc čtvrtletí“), and the last month, quarter or half of a year chrono cannot
  name ("the last month of next year"), is not read at all: it used to be read as last month or last week, or as the
  month it names; "last year in March" is still March of last year. „letos dosud“ used to be the whole year. After a trailing ask the next anaphoric period of its unit („A předchozí měsíc?“) is `no_anchor`: the
  conversation does not say which reading was taken. A quarter or half-year named by its number with a year ("the second quarter of 2025") is that period
  now, no longer left ungrounded (#213); a week, month or day of a stated year still is. Clarification labels name
  half-years („2. pololetí 2025“ / "H2 2025"), a week („týden od 19. 10. 2026“) and the trailing window („posledních 30
  dní“). A quarter or half-year by number whose span names any other period („1. a 2. čtvrtletí“, "last quarter and Q1",
  "Q2 2025 vs 2024", "Q3 and H1 2025", „Q1 a březen 2025“, a year joined by "vs" or „a“ — "Q2 this year vs last
  year", „2. čtvrtletí letos a loni“ —, a comparison with a time on its other side — "Q2 vs the same quarter last year",
  „2. čtvrtletí oproti stejnému období loni“, "Q2 vs a year ago" —, a count window — "Q1 and the last 3 months" — or year to date — "Q2 vs YTD")
  is not read as one, and neither is year to date beside another period ("year to date vs last year", "YTD vs the same
  period last year"); a year word
  with no joiner still says its year. A count of weeks or years ("last 6 weeks", „posledních 6 týdnů“) is not read:
  "last 6 weeks" used to be last week. Nor is a count of a larger period ("the last 2 months of the year", "the last 3
  months of the quarter", „poslední 2 měsíce roku“): it used to be the trailing count. The quarter table is shared with the conversation reader. Corpus 36 → 115 cases
  (eval bulk corpus 126 → 205).
  No wire change.

- **chrono — a recognised time phrase is always answered with its interval (TS-1).** A package that declares no
  date role and no period-code route used to get `UNGROUNDABLE` "no anchor date column in package", discarding an
  interval chrono had already computed. It now gets `OK` with `normalized.interval` and the `values` arm
  (`ValueBinding`, unused until now): `start`, `end` (datetime, half-open, the request's zone), and `p` (the period
  code, `yyyyMM` or `yyyyQn`) when the phrase names a period; `sql_preview` is empty and `explanation` names the
  package. The caller places the values. `UNGROUNDABLE` is left for a span nothing was read in, a missing reference
  date, and #214's `no_anchor`. The llm-gateway fallback may answer `values` as well: its prompt says so, and a
  `values` reply with no `sql_preview` is accepted. `chrono_ground_total` gains the label `application` (`filter` | `join` | `values` |
  `none`). No wire change: `GroundingResult.values = 2` existed. The eval corpus gains the `no-date-role` model.
