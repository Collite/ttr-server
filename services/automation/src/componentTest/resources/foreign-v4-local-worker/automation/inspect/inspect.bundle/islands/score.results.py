# SPDX-License-Identifier: Apache-2.0
fraction = pl.col("sampled") / pl.col("expected")
indicator = pl.when(pl.col("sampled") > 1).then(fraction).otherwise(None)
outputs = {"results": inputs["rows"].select("reading_id", indicator.alias("ratio"))}
