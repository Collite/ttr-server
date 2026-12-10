# SPDX-License-Identifier: Apache-2.0
outputs = {"results": inputs["rows"].select("reading_id", (pl.col("sampled") / pl.col("expected")).alias("ratio"))}
