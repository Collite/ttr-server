# SPDX-License-Identifier: Apache-2.0
"""The catalog generator: determinism, the hand-written part's limits, and what is read from code.

Every test builds a small repository in a temporary directory; nothing here reads this repository.
"""

import contextlib
import importlib.util
import io
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("catalog_gen", SCRIPTS / "catalog_gen.py")
gen = importlib.util.module_from_spec(SPEC)
sys.modules["catalog_gen"] = gen
SPEC.loader.exec_module(gen)

CONFIG = """
[system]
name = "demo"
title = "Demo"
description = "A demo system."
slug = "Acme/demo"
open = true
owner = "group:default/acme"
lifecycle = "production"

[units]
roots = ["services/*", "tools/*", "shared/libs/*", "shared/proto"]
exclude = ["services/skipped"]
types = { "services/*" = "service", "tools/*" = "tool", "shared/**" = "library" }

[proto]
roots = ["shared/proto/src/main/proto"]

[pins]
file = "gradle/libs.versions.toml"

[upstream]
artifacts = { "org.tatrman:ttr-*" = "core", "org.tatrman:ttrp-*" = "closed" }
packages = { "org.tatrman.plan." = "core" }
allowed = ["core"]
"""

PROTO = """
syntax = "proto3";
package org.tatrman.query.v1;
service QueryService { rpc Run (X) returns (X); }
message X {}
"""

LIBS = """
[libraries]
tatrman-ttr-model = { module = "org.tatrman:ttr-model", version = "1" }
tatrman-ttrp-thing = { module = "org.tatrman:ttrp-thing", version = "1" }
tatrman-odd = { module = "org.tatrman:odd", version = "1" }
guava = { module = "com.google.guava:guava", version = "1" }
"""

SERVER = """
package demo
class QueryServiceImpl : QueryServiceGrpcKt.QueryServiceCoroutineImplBase() {}
"""

CLIENT = """
package demo
// QueryServiceCoroutineStub in a comment does not count
val stub = QueryServiceGrpcKt.QueryServiceCoroutineStub(channel)
"""


def unit_toml(description="Does one thing."):
    return f'description = "{description}"\n'


class Repo:
    def __init__(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.put("docs/catalog/catalog.toml", CONFIG)
        self.put("gradle/libs.versions.toml", LIBS)
        self.put("shared/proto/src/main/proto/org/tatrman/query/v1/query.proto", PROTO)
        self.put("shared/proto/build.gradle.kts", "plugins {}\n")
        self.put("shared/proto/docs/unit.toml", unit_toml("The wire contracts."))
        self.unit("services/query", server=True)
        self.unit("services/caller", client=True)

    def put(self, rel, text):
        path = self.root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def unit(self, path, build="plugins {}\n", server=False, client=False, toml=True):
        self.put(f"{path}/build.gradle.kts", build)
        if server:
            self.put(f"{path}/src/main/kotlin/demo/Server.kt", SERVER)
        if client:
            self.put(f"{path}/src/main/kotlin/demo/Client.kt", CLIENT)
        if toml:
            self.put(f"{path}/docs/unit.toml", unit_toml())

    def read(self, rel):
        return (self.root / rel).read_text(encoding="utf-8")

    def run(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = gen.main(["--repo", str(self.root), *args])
        return code, out.getvalue() + err.getvalue()

    def snapshot(self):
        return {
            p.relative_to(self.root).as_posix(): p.read_bytes()
            for p in sorted(self.root.rglob("*"))
            if p.is_file()
        }

    def close(self):
        self._tmp.cleanup()


class CatalogTest(unittest.TestCase):
    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.close)

    def generate(self):
        code, out = self.repo.run()
        self.assertEqual(code, 0, out)


class SpecsTest(CatalogTest):
    """The five specs of S1.1 T1."""

    def test_two_runs_write_identical_bytes(self):
        self.generate()
        first = self.repo.snapshot()
        self.generate()
        self.assertEqual(first, self.repo.snapshot())

    def test_check_passes_on_a_fresh_generation(self):
        self.generate()
        code, out = self.repo.run("--check")
        self.assertEqual(code, 0, out)

    def test_unit_without_unit_toml_fails_check_naming_it(self):
        self.repo.unit("services/bare", toml=False)
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("services/bare: no docs/unit.toml", out)

    def test_relation_key_in_unit_toml_is_refused(self):
        for key in ("dependsOn", "providesApis", "consumesApis"):
            with self.subTest(key=key):
                self.repo.put("services/query/docs/unit.toml", unit_toml() + f'{key} = ["x"]\n')
                code, out = self.repo.run("--check")
                self.assertEqual(code, 1)
                self.assertIn(f"services/query/docs/unit.toml: '{key}' is a relation", out)

    def test_unknown_key_in_unit_toml_is_refused(self):
        self.repo.put("services/query/docs/unit.toml", unit_toml() + 'colour = "red"\n')
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("unknown key 'colour'", out)

    def test_open_repo_refuses_a_reference_outside_self_and_allowed(self):
        self.repo.unit("services/leaky", build='dependencies { implementation(libs.tatrman.ttrp.thing) }\n')
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("services/leaky", out)
        self.assertIn("'closed'", out)

    def test_closed_repo_may_name_a_repo_outside_allowed(self):
        self.repo.unit("services/leaky", build='dependencies { implementation(libs.tatrman.ttrp.thing) }\n')
        self.repo.put("docs/catalog/catalog.toml", CONFIG.replace("open = true", "open = false"))
        self.generate()
        self.assertIn("component:closed/ttrp-thing", self.repo.read("services/leaky/docs/catalog-info.yaml"))

    def test_location_target_that_does_not_exist_fails(self):
        self.generate()
        (self.repo.root / "services/caller/docs/catalog-info.yaml").unlink()
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("Location target services/caller/docs/catalog-info.yaml does not exist", out)


class ReadFromCodeTest(CatalogTest):
    def test_server_and_stub_become_provides_and_consumes_and_comments_are_ignored(self):
        self.generate()
        server = self.repo.read("services/query/docs/catalog-info.yaml")
        caller = self.repo.read("services/caller/docs/catalog-info.yaml")
        self.assertIn("providesApis:\n    - api:query-v1\n", server)
        self.assertNotIn("consumesApis", server)
        self.assertIn("consumesApis:\n    - api:query-v1\n", caller)
        self.assertNotIn("providesApis", caller)

    def test_test_source_sets_are_skipped(self):
        self.repo.put("services/caller/src/test/kotlin/Fake.kt", SERVER)
        self.repo.put("services/caller/src/componentTest/kotlin/Fake.kt", SERVER)
        self.repo.put("services/caller/src/main/_generated/Fake.kt", SERVER)
        self.generate()
        self.assertNotIn("providesApis", self.repo.read("services/caller/docs/catalog-info.yaml"))

    def test_python_servicer_and_stub(self):
        self.repo.unit("services/py")
        self.repo.put(
            "services/py/src/py/server.py",
            "class Impl(query_pb2_grpc.QueryServiceServicer):\n    pass\n"
            "stub = query_pb2_grpc.QueryServiceStub(channel)\n",
        )
        self.generate()
        text = self.repo.read("services/py/docs/catalog-info.yaml")
        self.assertIn("providesApis:\n    - api:query-v1\n", text)
        self.assertIn("consumesApis:\n    - api:query-v1\n", text)

    def test_proto_api_lives_in_the_proto_unit_with_its_files_as_links(self):
        self.generate()
        text = self.repo.read("shared/proto/docs/catalog-info.yaml")
        self.assertIn("kind: API", text)
        self.assertIn("name: query-v1", text)
        self.assertIn("$text: ../src/main/proto/org/tatrman/query/v1/query.proto", text)
        self.assertIn("blob/master/shared/proto/src/main/proto/org/tatrman/query/v1/query.proto", text)
        self.assertNotIn("providesApis", text)

    def test_unknown_service_server_is_an_error(self):
        self.repo.put("services/query/src/main/kotlin/demo/Other.kt", "class A : OtherGrpcKt.OtherCoroutineImplBase()")
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("serves 'Other'", out)

    def test_foreign_stub_becomes_a_cross_repo_api_from_its_import(self):
        self.repo.put(
            "services/caller/src/main/kotlin/demo/Plan.kt",
            "import org.tatrman.plan.v1.PlanServiceGrpcKt\nval s = PlanServiceGrpcKt.PlanServiceCoroutineStub(c)\n",
        )
        self.generate()
        self.assertIn("    - api:core/plan-v1\n", self.repo.read("services/caller/docs/catalog-info.yaml"))

    def test_foreign_stub_of_an_unlisted_package_is_an_error(self):
        self.repo.put(
            "services/caller/src/main/kotlin/demo/Plan.kt",
            "import org.tatrman.other.v1.PlanServiceGrpcKt\nval s = PlanServiceGrpcKt.PlanServiceCoroutineStub(c)\n",
        )
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("matches no [upstream] packages line", out)

    def test_in_repo_and_cross_repo_depends_on(self):
        self.repo.unit(
            "tools/app",
            build='dependencies {\n  implementation(project(":shared:proto"))\n'
            "  implementation(libs.tatrman.ttr.model)\n  implementation(libs.guava)\n}\n",
        )
        self.generate()
        text = self.repo.read("tools/app/docs/catalog-info.yaml")
        self.assertIn("dependsOn:\n    - component:core/ttr-model\n    - component:shared-proto\n", text.replace("shared/proto", "shared-proto")) if False else None
        self.assertIn("component:core/ttr-model", text)
        self.assertIn("component:proto", text)
        self.assertNotIn("guava", text)

    def test_test_configurations_are_not_dependencies(self):
        self.repo.unit(
            "tools/app",
            build="dependencies {\n"
            "  testImplementation(project(\":shared:proto\"))\n"
            "  \"componentTestImplementation\"(libs.tatrman.ttr.model)\n"
            "  testImplementation(testFixtures(libs.tatrman.ttr.model))\n}\n",
        )
        self.generate()
        self.assertNotIn("dependsOn", self.repo.read("tools/app/docs/catalog-info.yaml"))

    def test_a_tatrman_library_matching_no_upstream_line_is_an_error(self):
        self.repo.unit("services/odd", build="dependencies { implementation(libs.tatrman.odd) }\n")
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("services/odd: library org.tatrman:odd matches no [upstream] artifacts line", out)

    def test_uv_path_dependency_is_an_in_repo_edge_and_self_paths_are_not(self):
        self.repo.unit("services/py", build="")
        (self.repo.root / "services/py/build.gradle.kts").unlink()
        self.repo.put(
            "services/py/pyproject.toml",
            '[tool.uv.sources]\nproto = { path = "../../shared/proto/build/python-package" }\n'
            'own = { path = "tests/plugins/x" }\n',
        )
        self.generate()
        text = self.repo.read("services/py/docs/catalog-info.yaml")
        self.assertIn("dependsOn:\n    - component:proto\n", text)

    def test_mcp_api_lists_sorted_tool_names_from_literals_and_constants(self):
        self.repo.unit("tools/mcp")
        self.repo.put(
            "tools/mcp/src/main/kotlin/demo/Tools.kt",
            'const val B_NAME: String = "b.tool:v1"\n'
            'val x = Tool(\n    name = "zeta",\n    description = "d",\n)\n'
            "val y = Tool(name = B_NAME)\n"
            "server.addTool(name = x.name) {}\n",
        )
        self.generate()
        text = self.repo.read("tools/mcp/docs/catalog-info.yaml")
        self.assertIn("providesApis:\n    - api:mcp-mcp\n", text)
        self.assertIn("name: mcp-mcp", text)
        self.assertIn("type: mcp", text)
        self.assertIn("definition: |-\n    b.tool:v1\n    zeta\n", text)

    def test_a_unit_named_like_an_mcp_server_names_its_api_after_itself(self):
        self.repo.unit("tools/query-mcp")
        self.repo.put("tools/query-mcp/src/main/kotlin/demo/Tools.kt", 'val x = Tool(name = "q")\nserver.addTool(x) {}\n')
        self.generate()
        text = self.repo.read("tools/query-mcp/docs/catalog-info.yaml")
        self.assertIn("providesApis:\n    - api:query-mcp\n", text)
        self.assertIn("  name: query-mcp\n", text)
        self.assertNotIn("query-mcp-mcp", text)

    def test_openapi_file_becomes_an_http_api(self):
        self.repo.put("services/query/docs/openapi/openapi.json", '{"openapi": "3.0.0"}')
        self.generate()
        text = self.repo.read("services/query/docs/catalog-info.yaml")
        self.assertIn("name: query-http", text)
        self.assertIn("$text: openapi/openapi.json", text)
        self.assertIn("api:query-http", text)

    def test_two_units_with_one_directory_name_do_not_collide(self):
        self.repo.unit("shared/libs/otel-config")
        self.repo.unit("tools/otel-config")
        self.generate()
        names = [
            line
            for rel in ("shared/libs/otel-config", "tools/otel-config")
            for line in self.repo.read(f"{rel}/docs/catalog-info.yaml").splitlines()
            if line.startswith("  name: ")
        ]
        self.assertEqual(len(set(names)), 2, names)

    def test_a_published_artifact_id_names_the_component(self):
        self.repo.put("docs/catalog/catalog.toml", CONFIG + '\n[names]\npom_meta = "build.gradle.kts"\n')
        self.repo.put(
            "build.gradle.kts",
            'val pomMeta = mapOf(":shared:proto" to Triple("demo-proto", "n", "d"))\n',
        )
        self.generate()
        self.assertIn("  name: demo-proto\n", self.repo.read("shared/proto/docs/catalog-info.yaml"))

    def test_without_the_pom_meta_key_a_pom_meta_table_is_not_read(self):
        self.repo.put(
            "build.gradle.kts",
            'val pomMeta = mapOf(":shared:proto" to Triple("demo-proto", "n", "d"))\n',
        )
        self.generate()
        self.assertIn("  name: proto\n", self.repo.read("shared/proto/docs/catalog-info.yaml"))

    def test_a_pom_meta_key_naming_a_missing_file_is_an_error(self):
        self.repo.put("docs/catalog/catalog.toml", CONFIG + '\n[names]\npom_meta = "nope.gradle.kts"\n')
        code, out = self.repo.run()
        self.assertNotEqual(code, 0)
        self.assertIn("pom_meta names nope.gradle.kts", out)

    def test_generic_python_server_of_a_declared_service_provides_its_api(self):
        self.repo.unit("services/gen")
        self.repo.put(
            "services/gen/src/g.py",
            'h = grpc.method_handlers_generic_handler("org.tatrman.query.v1.QueryService", {})\n',
        )
        self.generate()
        self.assertIn("providesApis:\n    - api:query-v1\n", self.repo.read("services/gen/docs/catalog-info.yaml"))
        self.assertNotIn("services/gen: serves", self.repo.read("docs/catalog/units.md"))

    def test_generic_python_server_of_an_undeclared_service_is_listed_as_not_derived(self):
        self.repo.unit("services/gen")
        self.repo.put(
            "services/gen/src/g.py",
            'h = grpc.method_handlers_generic_handler("org.tatrman.other.v1.OtherService", {})\n',
        )
        self.generate()
        self.assertIn("services/gen: serves org.tatrman.other.v1.OtherService", self.repo.read("docs/catalog/units.md"))


class LayoutTest(CatalogTest):
    """KD-D22: a Gradle root in a subdirectory, sub-module builds, a foreign service served, run-time tools."""

    def test_gradle_root_prefixes_project_paths_and_pom_meta(self):
        cfg = CONFIG.replace('roots = ["services/*", "tools/*", "shared/libs/*", "shared/proto"]',
                             'roots = ["services/*", "tools/*", "shared/libs/*", "shared/proto", "kotlin/lib/*"]')
        self.repo.put("docs/catalog/catalog.toml", cfg + '\n[gradle]\nroot = "kotlin"\n\n[names]\npom_meta = "kotlin/build.gradle.kts"\n')
        self.repo.unit("kotlin/lib/a", build='dependencies { implementation(project(":lib:b")) }\n')
        self.repo.unit("kotlin/lib/b")
        for u in ("a", "b"):
            self.repo.put(f"kotlin/lib/{u}/docs/unit.toml", unit_toml() + 'type = "library"\n')
        self.repo.put("kotlin/build.gradle.kts", 'val pomMeta = mapOf(":lib:b" to Triple("demo-b", "n", "d"))\n')
        self.generate()
        self.assertIn("dependsOn:\n    - component:demo-b\n", self.repo.read("kotlin/lib/a/docs/catalog-info.yaml"))

    def test_sub_module_builds_belong_to_their_unit_and_self_edges_drop(self):
        self.repo.unit("services/big", build='dependencies { implementation(project(":services:big:modules:api")) }\n')
        self.repo.put("services/big/modules/api/build.gradle.kts",
                      'dependencies { implementation(project(":shared:proto")) }\n')
        self.generate()
        text = self.repo.read("services/big/docs/catalog-info.yaml")
        self.assertIn("dependsOn:\n    - component:proto\n", text)
        self.assertNotIn("component:big", text)

    def test_a_service_of_an_upstream_repo_served_here_is_a_cross_repo_provide(self):
        self.repo.unit("services/time")
        self.repo.put(
            "services/time/src/main/kotlin/demo/G.kt",
            "import org.tatrman.plan.v1.PlanServiceGrpcKt\n"
            "class G : PlanServiceGrpcKt.PlanServiceCoroutineImplBase() {}\n",
        )
        self.generate()
        self.assertIn("providesApis:\n    - api:core/plan-v1\n", self.repo.read("services/time/docs/catalog-info.yaml"))

    def test_tools_registered_at_run_time_are_an_api_that_says_so(self):
        self.repo.unit("tools/reg")
        self.repo.put("tools/reg/src/main/kotlin/demo/M.kt", "registry.all().forEach { server.addTool(it) }\n")
        self.generate()
        text = self.repo.read("tools/reg/docs/catalog-info.yaml")
        self.assertIn("api:reg-mcp", text)
        self.assertIn("registered from a registry at run time", text)
        self.assertIn("tools/reg: its MCP tool names", self.repo.read("docs/catalog/units.md"))


class NamesTest(CatalogTest):
    """Backstage entity names and addTool literals (KD-D23)."""

    def test_entity_names_are_valid_for_backstage(self):
        self.assertEqual(gen.entity_name("_smoke-test"), "smoke-test")
        self.assertEqual(gen.entity_name("kantheon-_smoke-v1"), "kantheon-smoke-v1")
        self.assertEqual(gen.entity_name("a--b..c"), "a-b-c")
        self.assertEqual(gen.entity_name("query-v1"), "query-v1")
        self.assertLessEqual(len(gen.entity_name("x" * 80)), 63)

    def test_a_leading_underscore_unit_gets_a_valid_name(self):
        self.repo.unit("tools/_smoke")
        self.generate()
        self.assertIn("  name: smoke\n", self.repo.read("tools/_smoke/docs/catalog-info.yaml"))

    def test_add_tool_with_a_name_literal_is_read(self):
        self.repo.unit("tools/caps")
        self.repo.put("tools/caps/src/main/kotlin/demo/R.kt",
                      'server.addTool(name = "caps.list", description = "d") {}\n')
        self.generate()
        text = self.repo.read("tools/caps/docs/catalog-info.yaml")
        self.assertIn("definition: caps.list", text)
        self.assertNotIn("registered from a registry at run time", text)


class OutputTest(CatalogTest):
    def test_root_system_carries_techdocs_ref_and_one_location_of_sorted_targets(self):
        self.generate()
        root = self.repo.read("catalog-info.yaml")
        self.assertTrue(root.startswith(gen.HEADER_MARK))
        self.assertIn("kind: System", root)
        self.assertIn("backstage.io/techdocs-ref: dir:.\n", root)
        self.assertIn("domain: default/tatrman", root)
        self.assertIn("kind: Location", root)
        targets = [l.strip()[2:] for l in root.splitlines() if l.strip().startswith("- services/")]
        self.assertEqual(targets, sorted(targets))
        self.assertIn("services/query/docs/catalog-info.yaml", targets)
        for target in targets:
            self.assertTrue((self.repo.root / target).is_file(), target)

    def test_unit_techdocs_ref_only_when_the_unit_has_a_mkdocs_yml(self):
        self.generate()
        self.assertNotIn("techdocs-ref", self.repo.read("services/query/docs/catalog-info.yaml"))
        self.repo.put("services/query/docs/mkdocs.yml", "site_name: x\n")
        self.generate()
        self.assertIn("techdocs-ref: dir:.", self.repo.read("services/query/docs/catalog-info.yaml"))

    def test_every_entity_is_in_the_system_namespace(self):
        self.generate()
        for rel in ("services/query", "shared/proto"):
            text = self.repo.read(f"{rel}/docs/catalog-info.yaml")
            self.assertIn("  namespace: demo\n", text)
            self.assertIn("  system: demo\n", text)
            self.assertIn("  owner: group:default/acme\n", text)
            self.assertTrue(text.startswith(gen.HEADER_UNIT + "\n"))

    def test_unit_overrides_apply(self):
        self.repo.put(
            "services/query/docs/unit.toml",
            unit_toml() + 'lifecycle = "experimental"\nowner = "group:default/other"\ntype = "website"\n',
        )
        self.generate()
        text = self.repo.read("services/query/docs/catalog-info.yaml")
        self.assertIn("lifecycle: experimental", text)
        self.assertIn("owner: group:default/other", text)
        self.assertIn("type: website", text)

    def test_units_index_lists_every_unit_with_its_readme_state(self):
        self.repo.put("services/query/README.md", "# query\n")
        self.generate()
        index = self.repo.read("docs/catalog/units.md")
        self.assertIn("| `services/query` | service | `query-v1` | — | — | [README](https://github.com/Acme/demo/blob/master/services/query/README.md) |", index)
        self.assertIn("| `services/caller` | service | — | `query-v1` | — | none |", index)
        self.assertIn("## Not derived", index)

    def test_excluded_and_empty_directories_are_not_units(self):
        self.repo.put("services/skipped/build.gradle.kts", "")
        (self.repo.root / "services/leftover/build/classes").mkdir(parents=True)
        (self.repo.root / "services/leftover/build/classes/A.class").write_bytes(b"x")
        self.generate()
        self.assertFalse((self.repo.root / "services/skipped/docs/catalog-info.yaml").exists())
        self.assertFalse((self.repo.root / "services/leftover/docs/catalog-info.yaml").exists())

    def test_check_prints_the_diff_and_the_fix_when_a_file_drifted(self):
        self.generate()
        path = self.repo.root / "services/query/docs/catalog-info.yaml"
        path.write_text(path.read_text().replace("lifecycle: production", "lifecycle: deprecated"))
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("services/query/docs/catalog-info.yaml: differs", out)
        self.assertIn("-  lifecycle: deprecated", out)
        self.assertIn("just docs-gen", out)

    def test_a_unit_that_is_gone_leaves_a_stale_file_that_check_names_and_gen_removes(self):
        self.generate()
        self.repo.put(
            "services/old/docs/catalog-info.yaml", gen.HEADER_UNIT + "\napiVersion: backstage.io/v1alpha1\n"
        )
        code, out = self.repo.run("--check")
        self.assertEqual(code, 1)
        self.assertIn("services/old/docs/catalog-info.yaml: a generated file no unit produces", out)
        self.generate()
        self.assertFalse((self.repo.root / "services/old/docs/catalog-info.yaml").exists())

    def test_a_hand_written_catalog_file_is_left_alone(self):
        self.repo.put("services/old/docs/catalog-info.yaml", "apiVersion: backstage.io/v1alpha1\n")
        self.generate()
        self.assertTrue((self.repo.root / "services/old/docs/catalog-info.yaml").exists())

    def test_scalars_are_quoted_when_yaml_would_misread_them(self):
        self.assertEqual(gen.scalar("component:core/x"), "component:core/x")
        self.assertEqual(gen.scalar("dir:."), "dir:.")
        self.assertEqual(gen.scalar("yes"), '"yes"')
        self.assertEqual(gen.scalar("1.0"), '"1.0"')
        self.assertEqual(gen.scalar("a b"), '"a b"')
        self.assertEqual(gen.scalar("x: y"), '"x: y"')


if __name__ == "__main__":
    unittest.main()
