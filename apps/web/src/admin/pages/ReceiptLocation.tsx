// 文件版本：V0.02
import React from "react";
import type { AdminPageProps } from "../types";

type Place = { id: string; warehouseId: string };
type Warehouse = { id: string; name?: string };
type Source = {
  api: AdminPageProps["api"];
  sourceType: "purchase" | "transfer" | "movement";
  sourceId: string;
  fromLocation?: string;
  warehouse: string;
};

export function RegisterReceiptLocation({ api, sourceType, sourceId, fromLocation, warehouse, locations, refresh }: Source & {
  locations: Place[];
  refresh: () => void;
}) {
  const [open, setOpen] = React.useState(false);
  const [code, setCode] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [message, setMessage] = React.useState("");
  const [error, setError] = React.useState("");
  const [pending, setPending] = React.useState<{ location: string; reviewId: string }>();
  const attempt = React.useRef<{ id: string; key: string } | undefined>(undefined);
  const id = code.trim();
  const known = locations.some(l => l.id === id && l.warehouseId === warehouse);
  if (!warehouse || !sourceId || (sourceType === "movement" && !fromLocation)) return null;

  async function submit() {
    if (busy || !id || known) return;
    if (attempt.current?.id !== id) attempt.current = { id, key: crypto.randomUUID() };
    setBusy(true);
    setError("");
    setMessage("");
    try {
      const result = await api.post<{ status: string; reviewId: string }>("/api/v1/inventory/warehouse-locations/requests", {
        source_type: sourceType, source_id: sourceId, warehouse_id: warehouse, location_id: id,
        ...(fromLocation ? { from_location_id: fromLocation } : {}), idempotency_key: attempt.current.key,
      });
      setPending(result.status === "pending_review" ? { location: id, reviewId: result.reviewId } : undefined);
      if (result.status === "rejected") {
        attempt.current = undefined;
        setError("库位申请未通过，请核对仓库和编号。");
      } else if (result.status === "approved") {
        setMessage("库位已登记，请选择后再确认本次业务。");
        refresh();
      } else if (result.status === "pending_review") {
        setMessage("库位申请已提交。审批通过后请刷新库位，选择新库位再确认本次业务。");
      } else {
        setError("未取得审批状态，请核对后重试。");
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "申请未成功，请核对后重试。");
    } finally {
      setBusy(false);
    }
  }

  async function withdraw() {
    if (busy || !pending) return;
    setBusy(true);
    setError("");
    setMessage("");
    try {
      await api.post(`/api/v1/inventory/warehouse-locations/requests/${encodeURIComponent(pending.reviewId)}/withdraw`, {});
      attempt.current = undefined;
      setPending(undefined);
      setMessage("申请已撤回，可重新申请。");
    } catch (e) {
      setError(e instanceof Error ? e.message : "撤回未成功，请核对后重试。");
    } finally {
      setBusy(false);
    }
  }

  return <div>
    <button type="button" onClick={refresh}>刷新库位</button>
    <button type="button" disabled={busy} onClick={() => setOpen(v => !v)}>{open ? "收起申请" : "申请新库位"}</button>
    {open && <fieldset>
      <legend>新库位审批</legend>
      <label>新库位编号<input disabled={busy} value={code} onChange={event => {
        setCode(event.target.value); setError(""); setMessage("");
      }} /></label>
      <p>批准后在所选仓库登记为正式库位。提交申请不会变动库存。</p>
      {known && <p role="status">这个库位已登记，可直接选择。</p>}
      <button type="button" disabled={!id || known || busy} onClick={() => void submit()}>提交库位审批</button>
      {!known && message && <p role="status">{message}</p>}
      {pending && !locations.some(l => l.id === pending.location) && <button type="button" disabled={busy}
        onClick={() => void withdraw()}>撤回申请（{pending.location}）</button>}
      {error && <p role="alert">{error}</p>}
    </fieldset>}
  </div>;
}

export function ReceiptDestination(props: Source & {
  fallback?: Warehouse[];
  setWarehouse: (id: string) => void;
  location: string;
  setLocation: (id: string) => void;
  testPrefix: string;
}) {
  const { api, sourceId, sourceType, fromLocation, warehouse, setWarehouse, location, setLocation, testPrefix } = props;
  const movement = sourceType === "movement";
  const [options, setOptions] = React.useState<{ warehouses: Warehouse[]; locations: Place[] }>();
  const [revision, refresh] = React.useReducer(n => n + 1, 0);
  const [error, setError] = React.useState("");
  const list = React.useId();
  React.useEffect(() => {
    let current = true;
    setOptions(undefined);
    setError("");
    if (!sourceId || (movement && !fromLocation)) return;
    const query = new URLSearchParams({ source_type: sourceType, source_id: sourceId });
    if (fromLocation) query.set("from_location_id", fromLocation);
    api.get<{ warehouses: Warehouse[]; locations: Place[] }>("/api/v1/inventory/warehouse-locations/receipt-options?" + query)
      .then(data => { if (current) setOptions(data); })
      .catch(() => { if (current) setError("收货库位读取失败，请核对后刷新。"); });
    return () => { current = false; };
  }, [api, sourceId, sourceType, fromLocation, movement, revision]);
  const warehouses = options?.warehouses ?? props.fallback ?? [];
  const locations = (options?.locations ?? []).filter(l => l.warehouseId === warehouse);
  function chooseWarehouse(id: string) {
    setWarehouse(id);
    setLocation("");
  }
  return <>
    {(!movement || fromLocation) && <label>{movement ? "调拨接收仓库" : "收货仓库"}
      {warehouses.length ? <select data-testid={testPrefix + "-warehouse"} value={warehouse} onChange={e => chooseWarehouse(e.target.value)}>
        <option value="">请选择仓库</option>
        {warehouses.map(w => <option key={w.id} value={w.id}>{w.name ?? w.id}</option>)}
      </select> : <input data-testid={testPrefix + "-warehouse"} placeholder="仓库编号" value={warehouse} onChange={e => chooseWarehouse(e.target.value)} />}
    </label>}
    <label>{movement ? "入库位置" : "收货库位"}
      <input data-testid={testPrefix + (movement ? "-to" : "-location")} value={location} list={locations.length ? list : undefined}
        onChange={event => setLocation(event.target.value)} />
    </label>
    <datalist id={list}>{locations.map(l => <option key={l.id} value={l.id} />)}</datalist>
    {error && <p role="alert">{error} {!warehouse && <button type="button" onClick={refresh}>刷新库位</button>}</p>}
    <RegisterReceiptLocation key={JSON.stringify([sourceId, fromLocation, warehouse])} {...props} locations={locations} refresh={refresh} />
  </>;
}
