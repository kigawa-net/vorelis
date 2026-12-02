import { useLoaderData, useNavigation, useSearchParams } from "react-router"
import type { LoaderFunctionArgs } from "react-router"
import { useState } from "react"
import { api, ApiError } from "./api"
import type { Policies, PolicySettings } from "./api"
import { PageHeading } from "./PageHeading"

type Channel = { id: string; discordId: string; name: string }

export async function loadChannels({ request }: LoaderFunctionArgs) {
  const requestedGuild = new URL(request.url).searchParams.get("guildId")
  const { guilds, manageGuildIds = [] } = await api.me(request.signal)
  const manageable = guilds.filter((guild) => manageGuildIds.includes(guild.id))
  const guildId = manageable.find((guild) => guild.id === requestedGuild)?.id ?? manageable[0]?.id
  if (!guildId) return { manageable, guildId, channels: [] as Channel[], policies: null, denied: false }
  try {
    const [channels, policies] = await Promise.all([
      api.channels(guildId, request.signal),
      api.policies(guildId, request.signal),
    ])
    return { manageable, guildId, channels, policies, denied: false }
  } catch (error) {
    if (error instanceof ApiError && error.status === 403) {
      return { manageable, guildId, channels: [] as Channel[], policies: null, denied: true }
    }
    throw error
  }
}

const numberFields = [
  ["minimumMembers", "最小人数"],
  ["startDelaySeconds", "開始までの待機（秒）"],
  ["stopDelaySeconds", "停止までの待機（秒）"],
] as const

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b)

function PolicyForm({ title, channels, initial, base, onSave, onReset, onClose, onDone }: {
  title: string
  channels: Channel[]
  initial: PolicySettings
  /** For a channel override: the guild default. Only differing keys are stored. */
  base?: PolicySettings
  onSave: (settings: Partial<PolicySettings>) => Promise<void>
  onReset?: () => Promise<void>
  onClose?: () => void
  onDone: (text: string) => void
}) {
  const [values, setValues] = useState<Record<string, string>>({
    minimumMembers: String(initial.minimumMembers),
    startDelaySeconds: String(initial.startDelaySeconds),
    stopDelaySeconds: String(initial.stopDelaySeconds),
    maximumDurationSeconds: initial.maximumDurationSeconds === null ? "" : String(initial.maximumDurationSeconds),
  })
  const [enabled, setEnabled] = useState(initial.enabled)
  const [targets, setTargets] = useState(new Set(initial.targetChannels))
  const [excluded, setExcluded] = useState(new Set(initial.excludedChannels))
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({})
  const [message, setMessage] = useState<{ text: string } | null>(null)
  const [busy, setBusy] = useState(false)

  function toggle(set: Set<string>, update: (next: Set<string>) => void, id: string) {
    const next = new Set(set)
    if (!next.delete(id)) next.add(id)
    update(next)
  }

  function collect(): Partial<PolicySettings> {
    // Unknown IDs (not in the channel list) are kept as they are so saving never drops them.
    const full = {
      enabled,
      targetChannels: [...targets],
      minimumMembers: Number(values.minimumMembers),
      startDelaySeconds: Number(values.startDelaySeconds),
      stopDelaySeconds: Number(values.stopDelaySeconds),
      excludedChannels: [...excluded],
      excludedUsers: initial.excludedUsers,
      // The form has no role editor yet, so carry the value through unchanged. It is omitted when the
      // override does not define it, so the effective policy keeps inheriting the guild default.
      ...(initial.allowedRoleIds === undefined ? {} : { allowedRoleIds: initial.allowedRoleIds }),
      maximumDurationSeconds: values.maximumDurationSeconds.trim() === "" ? null : Number(values.maximumDurationSeconds),
    } satisfies Partial<PolicySettings>
    if (!base) return full
    return Object.fromEntries(Object.entries(full).filter(([key, value]) =>
      !same(value, (base as unknown as Record<string, unknown>)[key]))) as Partial<PolicySettings>
  }

  async function run(action: () => Promise<void>, success: string) {
    setBusy(true)
    setMessage(null)
    setFieldErrors({})
    try {
      await action()
      onDone(success)
    } catch (error) {
      if (error instanceof ApiError && error.status === 400) {
        setFieldErrors(Object.fromEntries(Object.entries(error.fields).map(([key, text]) => [key.replace(/^settings\./, ""), text])))
        setMessage({ text: "入力内容に誤りがあります。" })
      } else if (error instanceof ApiError && error.status === 403) {
        setMessage({ text: "このポリシーを変更する権限がありません。" })
      } else {
        setMessage({ text: "保存に失敗しました。" })
      }
    } finally {
      setBusy(false)
    }
  }

  const checkboxes = (name: string, label: string, selected: Set<string>, update: (next: Set<string>) => void) => (
    <fieldset>
      <legend>{label}</legend>
      {channels.length === 0 && <span className="message">チャンネルがありません。</span>}
      {channels.map((channel) => (
        <label key={channel.id}>
          <input type="checkbox" name={name} checked={selected.has(channel.discordId)} disabled={busy}
            onChange={() => toggle(selected, update, channel.discordId)} />
          {channel.name}
        </label>
      ))}
      {fieldErrors[name] && <span className="field-error" role="alert">{label}: {fieldErrors[name]}</span>}
    </fieldset>
  )

  return (
    <form className="panel policy-form" aria-label={title} onSubmit={(event) => {
      event.preventDefault()
      void run(() => onSave(collect()), "保存しました。")
    }}>
      <h2>{title}</h2>
      <label>
        <input type="checkbox" checked={enabled} disabled={busy} onChange={(event) => setEnabled(event.target.checked)} />
        自動録音を有効にする
      </label>
      {numberFields.map(([key, label]) => (
        <label key={key}>{label}
          <input type="number" value={values[key]} disabled={busy}
            onChange={(event) => setValues({ ...values, [key]: event.target.value })} />
          {fieldErrors[key] && <span className="field-error" role="alert">{label}: {fieldErrors[key]}</span>}
        </label>
      ))}
      <label>最大録音時間（秒・空欄で無制限）
        <input type="number" value={values.maximumDurationSeconds} disabled={busy}
          onChange={(event) => setValues({ ...values, maximumDurationSeconds: event.target.value })} />
        {fieldErrors.maximumDurationSeconds && (
          <span className="field-error" role="alert">最大録音時間: {fieldErrors.maximumDurationSeconds}</span>
        )}
      </label>
      {checkboxes("targetChannels", "対象チャンネル（未選択で全て）", targets, setTargets)}
      {checkboxes("excludedChannels", "除外チャンネル", excluded, setExcluded)}
      {fieldErrors.channelId && <span className="field-error" role="alert">チャンネル: {fieldErrors.channelId}</span>}
      <div className="policy-actions">
        <button type="submit" className="primary" disabled={busy}>保存</button>
        {onReset && (
          <button type="button" disabled={busy} onClick={() => void run(onReset, "既定に戻しました。")}>既定に戻す（リセット）</button>
        )}
        {onClose && <button type="button" onClick={onClose}>閉じる</button>}
        {message && <span role="alert" className="error">{message.text}</span>}
      </div>
    </form>
  )
}

export function ChannelsPage() {
  const { manageable, guildId, channels, policies: loaded, denied } = useLoaderData<typeof loadChannels>()
  const [, setSearchParams] = useSearchParams()
  const { state } = useNavigation()
  // Keyed by guild so a freshly loaded guild never shows another guild's edited state.
  const [saved, setSaved] = useState<Policies | null>(null)
  const [editing, setEditing] = useState<string | null>(null)
  const [notice, setNotice] = useState("")
  const policies = saved && saved.guildId === guildId ? saved : loaded

  if (!guildId || !policies) {
    return (
      <>
        <PageHeading title="Channels" description="自動録音の既定ポリシーとチャンネル別の上書きを設定します。" />
        <section className="panel">
          {denied
            ? <p className="message error" role="alert">この Guild のポリシーを閲覧する権限がありません。</p>
            : <p className="message" role="status">ポリシーを編集できる Guild がありません（サーバー管理権限が必要です）。</p>}
        </section>
      </>
    )
  }

  const save = (channelId: string | null) => async (settings: Partial<PolicySettings>) => {
    setSaved(await api.savePolicy(guildId, channelId, settings))
  }
  const overrideFor = (channelId: string) => policies.overrides.find((item) => item.channelId === channelId)

  return (
    <>
      <PageHeading title="Channels" description="自動録音の既定ポリシーとチャンネル別の上書きを設定します。">
        <label className="guild-picker">
          Guild
          <select value={guildId} onChange={(event) => { setEditing(null); setNotice(""); setSearchParams({ guildId: event.target.value }) }}>
            {manageable.map((guild) => <option key={guild.id} value={guild.id}>{guild.name || guild.discordId}</option>)}
          </select>
        </label>
      </PageHeading>
      <p className="panel policy-note" role="note">
        変更はボットが次にポリシーを読み込んだときに反映されます（ボットの起動時、または Discord の /record auto コマンド実行時）。
        録音中のセッションには影響しません。
      </p>
      {notice && <p className="panel policy-note success" role="status">{notice}</p>}
      <PolicyForm key={`${guildId}|default|${JSON.stringify(policies.default)}`} title="既定のポリシー" channels={channels}
        initial={policies.default} onSave={save(null)} onDone={setNotice} />
      <section className="panel" aria-label="チャンネル別の上書き" aria-busy={state === "loading"}>
        {channels.length === 0 ? (
          <p className="message" role="status">チャンネルがまだ登録されていません。</p>
        ) : (
          <div className="table-scroll" role="region" aria-label="チャンネル別の上書き" tabIndex={0}>
            <table>
              <thead><tr><th>チャンネル</th><th>状態</th><th></th></tr></thead>
              <tbody>
                {channels.map((channel) => {
                  const override = overrideFor(channel.id)
                  return (
                    <tr key={channel.id}>
                      <th scope="row">{channel.name}</th>
                      <td data-label="状態">{override ? `上書きあり（${Object.keys(override.overrides).join(", ") || "—"}）` : "既定に従う"}</td>
                      <td data-label="操作">
                        <button type="button" aria-label={`${channel.name} の上書きを編集`}
                          onClick={() => { setNotice(""); setEditing(editing === channel.id ? null : channel.id) }}>上書きを編集</button>
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      </section>
      {editing && channels.some((channel) => channel.id === editing) && (
        <PolicyForm
          key={`${guildId}|${editing}|${JSON.stringify(policies.default)}|${JSON.stringify(overrideFor(editing)?.settings)}`}
          title={`${channels.find((channel) => channel.id === editing)?.name} の上書き`}
          channels={channels}
          initial={overrideFor(editing)?.settings ?? policies.default}
          base={policies.default}
          onSave={save(editing)}
          onReset={overrideFor(editing) ? save(editing).bind(null, {}) : undefined}
          onClose={() => setEditing(null)}
          onDone={setNotice}
        />
      )}
    </>
  )
}
