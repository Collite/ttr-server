# inspect

## What this recipe decides

- `investigate`: ratio {ratio} exceeds limit
- `accept`: within limit (ratio: {ratio})

## What it reads

- `er.entity.measurement`

## What it does

- `outcome.investigate` → `record_result`: `expected` = `expected`, `reading` = `reading_id`, `sampled` = `sampled`
- `outcome.accept` → `record_result`: `expected` = `expected`, `reading` = `reading_id`, `sampled` = `sampled`

## Parameters


## Mode

`per-candidate`
