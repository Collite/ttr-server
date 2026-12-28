# release_payment_block

## What this recipe decides

- `release`
- `keep`

## What it reads

- `er.entity.customer_order`
- `er.entity.invoice`
- `er.entity.open_invoice`
- `er.entity.order_block`

## What it uses

- rule set `overdue_invoice`
- `overdue`: shared context `open_invoices` per `customer`

## Parameters

- `invoice_tolerance` = `50.00` (decimal)

## Mode

`per-candidate`
