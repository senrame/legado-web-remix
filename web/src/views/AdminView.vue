<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import {
  NAlert, NButton, NDataTable, NIcon, NInput, NInputNumber, NModal, NRadioButton, NRadioGroup,
  NSelect, NSpace, NSwitch, NTabs, NTabPane, useDialog, useMessage, type DataTableColumns,
} from 'naive-ui'
import { BookOutline, CloudDownloadOutline, GitNetworkOutline, GlobeOutline, HomeOutline, LockClosedOutline, PeopleOutline, ShieldCheckmarkOutline, SpeedometerOutline } from '@vicons/ionicons5'
import InviteManager from '@/components/InviteManager.vue'
import HelpTip from '@/components/HelpTip.vue'
import { useIsMobile } from '@/composables/useIsMobile'
import { mobileColumns } from '@/utils/mobileTable'
import { adminApi } from '@/api'
import { useUpdateStore, versionName } from '@/stores/update'
import { copyText } from '@/utils/clipboard'
import type { User } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { formatDate, formatTime } from '@/utils/media'
import { t } from '@/i18n'

const message = useMessage()
const dialog = useDialog()
const auth = useAuthStore()

const tab = ref('users')
const users = ref<User[]>([])
const loading = ref(false)
const settings = ref<Record<string, string>>({})
const sharedCloakSites = ref<readonly string[] | null>(null)
const sharedCloakSitesError = ref(false)

async function loadUsers() {
  loading.value = true
  try {
    users.value = await adminApi.users()
  } catch (e: any) {
    message.error(e.message)
  } finally {
    loading.value = false
  }
}

/** 接口返回的密钥占位符，原样提交表示不修改 */
const SECRET_MASK = '********'
const secretSet = ref(false)

/** 加载 / 保存后的设置，用来判断是否有未保存的修改 */
const savedSettings = ref('{}')
const dirty = computed(() => JSON.stringify(settings.value) !== savedSettings.value)

function applySettings(s: Record<string, string>) {
  settings.value = { ...s }
  savedSettings.value = JSON.stringify(settings.value)
  secretSet.value = s.capSecret === SECRET_MASK
}

async function loadSettings() {
  try {
    applySettings(await adminApi.settings())
  } catch (e: any) {
    message.error(e.message)
  }
}

watch(tab, async (value) => {
  if (value !== 'settings') return
  sharedCloakSitesError.value = false
  sharedCloakSites.value = null
  try { sharedCloakSites.value = await adminApi.sharedCloakSites() }
  catch (error: unknown) {
    if (!(error instanceof Error)) throw error
    sharedCloakSitesError.value = true
  }
})

/** 代理地址输入框的示例（直接写成模板静态属性时 vue-tsc 会报 v-for 变量未定义） */
const PROXY_URL_EXAMPLE = 'socks5://host:1080'
const PROXY_SITES_EXAMPLE = 'example.com, *.example.org'

interface NamedProxy {
  name: string
  url: string
  sites?: string
}

/** 代理列表在设置里存成 JSON 数组 [{name,url,sites}]，这里按行编辑 */
const proxyList = computed<NamedProxy[]>(() => {
  try {
    const v = JSON.parse(settings.value.proxyList || '[]')
    return Array.isArray(v) ? v : []
  } catch {
    return []
  }
})

function setProxyList(list: NamedProxy[]) {
  settings.value.proxyList = list.length ? JSON.stringify(list) : ''
}

function updateProxy(i: number, key: keyof NamedProxy, value: string) {
  setProxyList(proxyList.value.map((p, j) => (j === i ? { ...p, [key]: value } : p)))
}

function addProxy() {
  setProxyList([...proxyList.value, { name: '', url: '', sites: '' }])
}

function removeProxy(i: number) {
  setProxyList(proxyList.value.filter((_, j) => j !== i))
}

const testingProxy = ref<Record<number, boolean>>({})
async function testProxy(i: number, url: string) {
  const trimmed = url.trim()
  if (!trimmed) {
    message.warning(t('请先填写代理地址'))
    return
  }
  testingProxy.value[i] = true
  try {
    const r = await adminApi.testProxy(trimmed)
    message.success(t('代理连接正常：{0}://{1}:{2}（{3}ms）', [r.type.toLowerCase(), r.host, r.port, r.ms]))
  } catch (e: any) {
    message.error(e.message)
  } finally {
    testingProxy.value[i] = false
  }
}

function resetSettings() {
  settings.value = JSON.parse(savedSettings.value)
}

function onBeforeUnload(e: BeforeUnloadEvent) {
  if (!dirty.value) return
  e.preventDefault()
  e.returnValue = ''
}

onBeforeRouteLeave(() => {
  if (!dirty.value) return true
  return new Promise<boolean>((resolve) => {
    dialog.warning({
      title: t('有未保存的设置'),
      content: t('当前系统设置尚未保存，离开后修改将会丢失，确定离开吗？'),
      positiveText: t('离开'),
      negativeText: t('留在此页'),
      onPositiveClick: () => resolve(true),
      onNegativeClick: () => resolve(false),
      onClose: () => resolve(false),
    })
  })
})

onMounted(() => {
  window.addEventListener('beforeunload', onBeforeUnload)
  loadUsers()
  loadSettings()
  updates.load().catch(() => {})
})

onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', onBeforeUnload)
})

// ---------------- 检查更新：比较本镜像与仓库里 latest 镜像的构建时间 ----------------

const updates = useUpdateStore()
const updateStatus = computed(() => updates.status)
const checkingUpdate = ref(false)
const UPGRADE_CMD = 'docker compose pull && docker compose up -d'
const buildTimeText = (sec: number | null | undefined) => (sec ? formatDate(sec * 1000) : '')

async function checkUpdate() {
  checkingUpdate.value = true
  try {
    const s = await updates.check()
    if (s.error) message.error(t('检查更新失败：{0}', [s.error]))
    else if (s.hasUpdate) message.info(t('发现新版本'))
    else message.success(t('已是最新版本'))
  } catch (e: any) {
    message.error(e.message)
  } finally {
    checkingUpdate.value = false
  }
}

async function copyUpgradeCmd() {
  await copyText(UPGRADE_CMD)
  message.success(t('已复制'))
}

async function update(u: User, data: { enabled?: boolean; password?: string; canAddSource?: boolean }) {
  try {
    const nu = await adminApi.updateUser(u.id, data)
    Object.assign(u, nu)
    message.success(t('已更新'))
    return true
  } catch (e: any) {
    message.error(e.message)
    return false
  }
}

const resetTarget = ref<User | null>(null)
const resetPwd = ref('')

function remove(u: User) {
  dialog.warning({
    title: t('删除用户'),
    content: t('确定删除用户「{0}」？该用户的书架数据不会被立即清理。', [u.username]),
    positiveText: t('删除'),
    negativeText: t('取消'),
    onPositiveClick: async () => {
      try {
        await adminApi.deleteUser(u.id)
        await loadUsers()
      } catch (e: any) {
        message.error(e.message)
      }
    },
  })
}

const nameOf = (id: number | null) => users.value.find((u) => u.id === id)?.username ?? '-'

const desktopColumns: DataTableColumns<User> = [
  // 用户名、邀请人平分剩余宽度，其余列按内容定宽；操作列固定在右侧，手机上横向滚动时也能看到
  { title: 'ID', key: 'id', width: 56 },
  { title: t('用户名'), key: 'username', minWidth: 140, ellipsis: { tooltip: true } },
  {
    title: t('启用'),
    key: 'enabled',
    width: 72,
    align: 'center',
    render: (u) => h(NSwitch, { size: 'small', value: u.enabled, disabled: u.id === auth.user?.id, onUpdateValue: (v: boolean) => update(u, { enabled: v }) }),
  },
  {
    title: t('添加书源'),
    key: 'canAddSource',
    width: 100,
    align: 'center',
    // 管理员始终可以添加书源：显示为开启且不可修改
    render: (u) =>
      h(NSwitch, {
        size: 'small',
        value: u.role === 'admin' || u.canAddSource,
        disabled: u.role === 'admin',
        title: u.role === 'admin' ? t('管理员始终可以添加书源') : undefined,
        onUpdateValue: (v: boolean) => update(u, { canAddSource: v }),
      }),
  },
  { title: t('邀请人'), key: 'invitedBy', minWidth: 120, ellipsis: { tooltip: true }, render: (u) => nameOf(u.invitedBy) },
  { title: t('注册时间'), key: 'createdAt', width: 150, render: (u) => formatDate(u.createdAt) },
  {
    title: t('操作'),
    key: 'op',
    width: 150,
    fixed: 'right',
    render: (u) =>
      h(NSpace, { size: 4, wrap: false }, () => [
        h(NButton, { size: 'tiny', onClick: () => { resetTarget.value = u; resetPwd.value = '' } }, () => t('重置密码')),
        u.id !== auth.user?.id ? h(NButton, { size: 'tiny', type: 'error', ghost: true, onClick: () => remove(u) }, () => t('删除')) : null,
      ]),
  },
]

/** 手机上与书源列表一样：用户名（下面一行注册时间、邀请人） | 启用 | ⋮ 菜单 */
const isMobile = useIsMobile()
const mobileCols = computed(() =>
  mobileColumns<User>({
    selectable: false,
    name: (u) => u.username,
    sub: (u) =>
      [formatDate(u.createdAt), u.invitedBy ? t('邀请人：{0}', [nameOf(u.invitedBy)]) : '', u.role === 'admin' ? t('管理员') : '']
        .filter(Boolean)
        .join(' · '),
    enabled: (u) => u.enabled,
    disabled: (u) => u.id === auth.user?.id,
    onToggle: (u, v) => update(u, { enabled: v }),
    actions: (u) => [
      { key: 'reset', label: t('重置密码'), onSelect: () => { resetTarget.value = u; resetPwd.value = '' } },
      ...(u.role === 'admin'
        ? []
        : [{ key: 'source', label: u.canAddSource ? t('取消添加书源权限') : t('允许添加书源'), onSelect: () => update(u, { canAddSource: !u.canAddSource }) }]),
      ...(u.id !== auth.user?.id ? [{ key: 'delete', label: t('删除'), danger: true, onSelect: () => remove(u) }] : []),
    ],
  }),
)
const columns = computed(() => (isMobile.value ? mobileCols.value : desktopColumns))

async function doReset() {
  if (!resetTarget.value) return
  if (resetPwd.value.length < 6) {
    message.warning(t('密码至少 6 位'))
    return false
  }
  // 失败时保持弹窗打开，方便修改后重试
  if (!(await update(resetTarget.value, { password: resetPwd.value }))) return false
  resetTarget.value = null
}

const showCreate = ref(false)
const createForm = ref({ username: '', password: '' })
async function createUser() {
  try {
    await adminApi.createUser(createForm.value.username, createForm.value.password)
    showCreate.value = false
    createForm.value = { username: '', password: '' }
    await loadUsers()
  } catch (e: any) {
    message.error(e.message)
  }
}

const testingBrowser = ref<Record<string, boolean>>({})
async function testBrowser(key = 'browserCdp') {
  testingBrowser.value[key] = true
  try {
    const r = await adminApi.testBrowser(settings.value[key] || '')
    message.success(t('连接成功：{0}', [r.browser]))
  } catch (e: any) {
    message.error(e.message)
  } finally {
    testingBrowser.value[key] = false
  }
}

const savingSettings = ref(false)
async function saveSettings() {
  savingSettings.value = true
  try {
    applySettings(await adminApi.saveSettings(settings.value))
    await auth.loadConfig()
    await auth.fetchMe()
    message.success(t('设置已保存'))
  } catch (e: any) {
    message.error(e.message)
  } finally {
    savingSettings.value = false
  }
}
</script>

<template>
  <div class="page">
    <div class="page-header"><h2>{{ t('系统管理') }}</h2></div>
    <n-alert v-if="updateStatus?.hasUpdate" type="info" :title="t('发现新版本')" class="update-alert">
      {{ t('新版本 {0}，当前版本 {1}。在 docker compose 所在目录执行下面的命令升级：', [versionName(updateStatus.latestTime), versionName(updateStatus.buildTime)]) }}
      <div class="upgrade-cmd">
        <code>{{ UPGRADE_CMD }}</code>
        <n-button size="tiny" @click="copyUpgradeCmd">{{ t('复制') }}</n-button>
      </div>
    </n-alert>
    <n-tabs v-model:value="tab" type="line">
      <n-tab-pane name="users" :tab="t('用户 ({0})', [users.length])">
        <div class="bar">
          <div style="flex: 1" />
          <n-button size="small" type="primary" @click="showCreate = true">{{ t('添加用户') }}</n-button>
        </div>
        <n-data-table
          :columns="columns"
          :data="users"
          :loading="loading"
          size="small"
          :class="{ 'm-table': isMobile }"
          :scroll-x="isMobile ? undefined : 790"
          :table-layout="isMobile ? 'fixed' : 'auto'"
        />
      </n-tab-pane>

      <n-tab-pane name="invites" :tab="t('邀请码')">
        <invite-manager admin />
      </n-tab-pane>

      <n-tab-pane name="settings" :tab="t('系统设置')">
        <div class="settings-page">
          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="HomeOutline" />{{ t('基本') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('站点名称') }}</div>
                </div>
                <div class="set-control wide"><n-input v-model:value="settings.siteName" /></div>
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="PeopleOutline" />{{ t('注册与邀请') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('注册方式') }}</div>
                </div>
                <div class="set-control">
                  <n-radio-group v-model:value="settings.registrationMode" size="small">
                    <n-radio-button value="invite">{{ t('邀请码注册') }}</n-radio-button>
                    <n-radio-button value="closed">{{ t('关闭注册') }}</n-radio-button>
                  </n-radio-group>
                </div>
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="ShieldCheckmarkOutline" />{{ t('登录安全') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">
                    {{ t('登录注册人机验证') }}<help-tip>
                      {{ t('使用') }} <a href="https://capjs.js.org/guide/standalone/" target="_blank" rel="noopener">Cap Standalone</a>
                    </help-tip>
                  </div>
                </div>
                <div class="set-control">
                  <n-switch :value="settings.captchaEnabled === 'true'" @update:value="(v: boolean) => (settings.captchaEnabled = String(v))" />
                </div>
              </div>
              <template v-if="settings.captchaEnabled === 'true'">
                <div class="set-row sub stack">
                  <div class="set-label">{{ t('Cap 实例地址') }}</div>
                  <n-input v-model:value="settings.capEndpoint" placeholder="https://cap.example.com" />
                </div>
                <div class="set-row sub stack">
                  <div class="set-label">Site Key</div>
                  <n-input v-model:value="settings.capSiteKey" :placeholder="t('Cap 控制台中密钥的 Site Key')" />
                </div>
                <div class="set-row sub stack">
                  <div class="set-label">Secret</div>
                  <n-input
                    v-model:value="settings.capSecret"
                    type="password"
                    show-password-on="click"
                    :placeholder="t('该 Site Key 对应的 Secret（不是控制台的管理密钥）')"
                    autocomplete="off"
                    @focus="settings.capSecret === SECRET_MASK && (settings.capSecret = '')"
                    @blur="!settings.capSecret && secretSet && (settings.capSecret = SECRET_MASK)"
                  />
                </div>
              </template>
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('同一用户名输错锁定（次）') }}</div>
                </div>
                <div class="set-control">
                  <n-input-number :value="Number(settings.loginMaxFails ?? 5)" :min="0" size="small" class="num" @update:value="(v: number | null) => (settings.loginMaxFails = String(v ?? 5))" />
                </div>
              </div>
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('同一 IP 失败锁定（次）') }}</div>
                </div>
                <div class="set-control">
                  <n-input-number :value="Number(settings.loginIpMaxFails ?? 20)" :min="0" size="small" class="num" @update:value="(v: number | null) => (settings.loginIpMaxFails = String(v ?? 20))" />
                </div>
              </div>
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('锁定时长（秒）') }}</div>
                </div>
                <div class="set-control">
                  <n-input-number :value="Number(settings.loginLockSeconds ?? 300)" :min="1" size="small" class="num" @update:value="(v: number | null) => (settings.loginLockSeconds = String(v ?? 300))" />
                </div>
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="LockClosedOutline" />{{ t('书源与安全') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('允许所有用户添加书源') }}</div>
                  <p class="muted small">{{ t('开启后所有用户均可添加书源；关闭后仅单独授予权限的用户可添加。管理员始终可以添加书源。') }}</p>
                </div>
                <div class="set-control">
                  <n-switch :value="settings.allowUserSources === 'true'" @update:value="(v: boolean) => (settings.allowUserSources = String(v))" />
                </div>
              </div>
              <div class="set-row stack">
                <div class="set-text">
                  <div class="set-label">{{ t('允许访问的内网地址') }}</div>
                </div>
                <n-input
                  v-model:value="settings.privateNetworkAllowlist"
                  type="textarea"
                  :autosize="{ minRows: 2, maxRows: 6 }"
                  class="mono"
                  :placeholder="t('每行一个：主机名（nas.example.com）、通配（*.example.com）、IP（203.0.113.10）或网段（203.0.113.0/24）')"
                />
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="SpeedometerOutline" />{{ t('书源请求') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text"><div class="set-label">{{ t('搜索并发数') }}</div></div>
                <div class="set-control">
                  <n-input-number :value="Number(settings.searchConcurrency ?? 16)" :min="1" size="small" class="num" @update:value="(v: number | null) => (settings.searchConcurrency = String(v ?? 16))" />
                </div>
              </div>
              <div class="set-row">
                <div class="set-text"><div class="set-label">{{ t('单书源搜索超时（秒）') }}</div></div>
                <div class="set-control">
                  <n-input-number :value="Number(settings.searchTimeoutSeconds ?? 30)" :min="1" size="small" class="num" @update:value="(v: number | null) => (settings.searchTimeoutSeconds = String(v ?? 30))" />
                </div>
              </div>
              <div class="set-row">
                <div class="set-text"><div class="set-label">{{ t('目录、正文多页并发数') }}</div></div>
                <div class="set-control">
                  <n-input-number :value="Number(settings.threadCount ?? 8)" :min="1" size="small" class="num" @update:value="(v: number | null) => (settings.threadCount = String(v ?? 8))" />
                </div>
              </div>
              <div class="set-row stack">
                <div class="set-text"><div class="set-label">User-Agent</div></div>
                <n-input v-model:value="settings.userAgent" class="mono" :placeholder="t('留空使用内置的 Chrome UA')" />
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="GitNetworkOutline" />{{ t('代理') }}</h3>
            <div class="set-card">
              <div class="set-row stack">
                <div class="set-text">
                  <div class="set-label">{{ t('代理列表') }}<help-tip>{{ t('每个代理只用于它填写的网站，书源请求和浏览器访问这些网站时自动使用（Cloudflare 验证通过后的 Cookie 才有效）。其他网站一律直连，用户看不到地址和账号密码。') }}</help-tip></div>
                  <div class="set-desc">{{ t('支持 http、socks4、socks5，例如 socks5://user:pass@host:1080；网站填主机名或 *.后缀，逗号或换行分隔') }}</div>
                </div>
                <div class="proxy-list">
                  <div v-for="(p, i) in proxyList" :key="i" class="proxy-item">
                    <div class="proxy-row">
                      <n-input :value="p.name" size="small" class="proxy-name" :placeholder="t('名称')" @update:value="updateProxy(i, 'name', $event)" />
                      <n-input :value="p.url" size="small" class="mono" :placeholder="PROXY_URL_EXAMPLE" @update:value="updateProxy(i, 'url', $event)" />
                      <n-button size="small" :loading="!!testingProxy[i]" @click="testProxy(i, p.url)">{{ t('测试') }}</n-button>
                      <n-button size="small" quaternary type="error" @click="removeProxy(i)">{{ t('删除') }}</n-button>
                    </div>
                    <n-input
                      :value="p.sites || ''"
                      type="textarea"
                      size="small"
                      class="mono"
                      :rows="2"
                      :placeholder="PROXY_SITES_EXAMPLE"
                      @update:value="updateProxy(i, 'sites', $event)"
                    />
                  </div>
                  <n-button size="small" dashed @click="addProxy">{{ t('添加代理') }}</n-button>
                </div>
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="GlobeOutline" />{{ t('浏览器') }}</h3>
            <div class="set-card">
              <div class="set-row stack">
                <div class="set-text">
                  <div class="set-label">{{ t('默认浏览器调试地址') }}<help-tip>{{ t('未匹配 Cloak 站点的网页使用此浏览器，建议使用普通 Chromium。') }}</help-tip></div>
                </div>
                <div class="browser-cdp">
                  <n-input
                    v-model:value="settings.browserCdp"
                    class="mono"
                    placeholder="http://browser:9222"
                  />
                  <n-button :loading="testingBrowser.browserCdp" @click="testBrowser()">{{ t('测试连接') }}</n-button>
                </div>
              </div>
              <div class="set-row stack">
                <div class="set-text"><div class="set-label">{{ t('Cloak 浏览器调试地址') }}</div></div>
                <div class="browser-cdp">
                  <n-input v-model:value="settings.cloakBrowserCdp" class="mono" placeholder="http://cloak:9222" />
                  <n-button :loading="testingBrowser.cloakBrowserCdp" @click="testBrowser('cloakBrowserCdp')">{{ t('测试连接') }}</n-button>
                </div>
              </div>
              <div class="set-row stack">
                <div class="set-text"><div class="set-label">{{ t('使用 Cloak 的站点') }} · {{ t('手动维护') }}</div></div>
                <n-input v-model:value="settings.cloakBrowserSites" type="textarea" :autosize="{ minRows: 3, maxRows: 8 }" placeholder="example.com&#10;*.example.org" />
                <div class="muted small">{{ t('每行一个域名，或用逗号分隔。example.com 仅匹配自身，*.example.com 仅匹配子域名。Cloak 任务依次执行；连接失败不会自动切换浏览器。') }}</div>
              </div>
              <div class="set-row stack">
                <div class="set-label">{{ t('管理员共享的 Cloak 站点') }}</div>
                <p v-if="sharedCloakSitesError" class="muted small">{{ t('读取设置失败') }}</p>
                <n-input v-else-if="sharedCloakSites?.length" :value="sharedCloakSites.join('\n')" type="textarea" readonly :input-props="{ 'aria-label': t('管理员共享的 Cloak 站点') }" :autosize="{ minRows: 2, maxRows: 6 }" />
                <p v-else-if="sharedCloakSites" class="muted small">{{ t('暂无共享域名') }}</p>
                <p class="muted small">{{ t('与手动维护的全局规则同时生效；请在“我的 Cloak 站点”中管理自己的共享。') }}</p>
              </div>
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('使用远程浏览器') }}<help-tip>{{ t('书源要打开的网页在服务器的浏览器中打开，并实时显示画面') }}</help-tip></div>
                </div>
                <div class="set-control">
                  <n-switch :value="settings.remoteBrowserEnabled === 'true'" @update:value="(v: boolean) => (settings.remoteBrowserEnabled = String(v))" />
                </div>
              </div>
              <div v-if="settings.remoteBrowserEnabled === 'true' && settings.browserAvailable === 'false'" class="set-row sub">
                <n-alert type="warning" :bordered="false" class="set-alert">
                  {{ t('没有设置浏览器调试地址，远程浏览器不会生效。') }}
                </n-alert>
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title">{{ t('AI 书源修复') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('简单 JavaScript 免确认') }}</div>
                  <div class="set-desc">{{ t('仅对管理员的 AI 操作生效。服务端能验证为纯文本处理的脚本可自动校验；涉及外部能力或无法判断的脚本仍需确认。') }}</div>
                </div>
                <div class="set-control">
                  <n-switch :aria-label="t('简单 JavaScript 免确认')" :value="settings.aiSimpleScripts === 'true'" @update:value="(v: boolean) => (settings.aiSimpleScripts = String(v))" />
                </div>
              </div>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="BookOutline" />{{ t('本地书籍') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('允许上传本地书籍') }}<help-tip>{{ t('支持 EPUB、TXT、MOBI、AZW3、UMD、PDF') }}</help-tip></div>
                </div>
                <div class="set-control">
                  <n-switch :value="settings.localBookEnabled !== 'false'" @update:value="(v: boolean) => (settings.localBookEnabled = String(v))" />
                </div>
              </div>
              <template v-if="settings.localBookEnabled !== 'false'">
                <div class="set-row sub">
                  <div class="set-text"><div class="set-label">{{ t('单个文件上限（MB）') }}</div></div>
                  <div class="set-control">
                    <n-input-number :value="Number(settings.localBookMaxMb || 50)" :min="1" :max="1024" size="small" class="num" @update:value="(v: number | null) => (settings.localBookMaxMb = String(v ?? 50))" />
                  </div>
                </div>
                <div class="set-row sub">
                  <div class="set-text"><div class="set-label">{{ t('每个用户总空间（MB）') }}</div></div>
                  <div class="set-control">
                    <n-input-number :value="Number(settings.localBookQuotaMb || 100)" :min="1" size="small" class="num" @update:value="(v: number | null) => (settings.localBookQuotaMb = String(v ?? 100))" />
                  </div>
                </div>
              </template>
            </div>
          </section>

          <section class="set-group">
            <h3 class="set-group-title"><n-icon :component="CloudDownloadOutline" />{{ t('版本与更新') }}</h3>
            <div class="set-card">
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('当前版本') }}</div>
                  <div class="set-desc">
                    <template v-if="updateStatus?.buildTime"><span class="mono">{{ versionName(updateStatus.buildTime) }}</span> · {{ t('构建于 {0}', [buildTimeText(updateStatus.buildTime)]) }}</template>
                    <template v-else>{{ t('开发版（不检查更新）') }}</template>
                  </div>
                </div>
              </div>
              <div v-if="updateStatus?.buildTime" class="set-row">
                <div class="set-text">
                  <div class="set-label">
                    {{ t('最新版本') }}
                    <span v-if="updateStatus.hasUpdate" class="update-badge">{{ t('有更新') }}</span>
                  </div>
                  <div class="set-desc">
                    <template v-if="updateStatus.error">{{ t('检查失败：{0}', [updateStatus.error]) }}</template>
                    <template v-else-if="updateStatus.latestTime"><span class="mono">{{ versionName(updateStatus.latestTime) }}</span> · {{ t('构建于 {0}', [buildTimeText(updateStatus.latestTime)]) }}</template>
                    <template v-else>{{ t('还没有检查过') }}</template>
                    <template v-if="updateStatus.checkedAt"> · {{ t('{0}检查', [formatTime(updateStatus.checkedAt)]) }}</template>
                    <br />{{ updateStatus.image }}:latest
                  </div>
                </div>
                <div class="set-control">
                  <n-button size="small" :loading="checkingUpdate" @click="checkUpdate">{{ t('检查更新') }}</n-button>
                </div>
              </div>
              <div class="set-row">
                <div class="set-text">
                  <div class="set-label">{{ t('自动检查更新') }}</div>
                </div>
                <div class="set-control">
                  <n-switch :value="settings.updateCheckEnabled !== 'false'" @update:value="(v: boolean) => (settings.updateCheckEnabled = String(v))" />
                </div>
              </div>
            </div>
          </section>

          <!-- 固定在底部，有改动时提示 -->
          <div class="save-bar" :class="{ dirty }">
            <span class="save-hint">{{ dirty ? t('有未保存的修改') : t('所有修改已保存') }}</span>
            <n-button v-if="dirty" size="small" @click="resetSettings">{{ t('撤销') }}</n-button>
            <n-button type="primary" size="small" :disabled="!dirty" :loading="savingSettings" @click="saveSettings">{{ t('保存设置') }}</n-button>
          </div>
        </div>
      </n-tab-pane>
    </n-tabs>

    <n-modal :show="!!resetTarget" preset="dialog" :title="t('重置 {0} 的密码', [resetTarget?.username])" :positive-text="t('确定')"
      :negative-text="t('取消')" @positive-click="doReset" @update:show="(v: boolean) => !v && (resetTarget = null)">
      <n-input v-model:value="resetPwd" type="password" :placeholder="t('新密码（至少 6 位）')" />
    </n-modal>

    <n-modal v-model:show="showCreate" preset="card" :title="t('添加用户')" style="max-width: 400px">
      <n-space vertical>
        <n-input v-model:value="createForm.username" :placeholder="t('用户名')" />
        <n-input v-model:value="createForm.password" type="password" :placeholder="t('密码（至少 6 位）')" />      </n-space>
      <template #footer>
        <n-space justify="end"><n-button type="primary" @click="createUser">{{ t('创建') }}</n-button></n-space>
      </template>
    </n-modal>
  </div>
</template>

<style scoped>
.update-alert {
  margin-bottom: 12px;
}

.upgrade-cmd {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  flex-wrap: wrap;
}

.upgrade-cmd code {
  padding: 2px 8px;
  border-radius: 4px;
  background: color-mix(in srgb, var(--app-text) 8%, transparent);
  word-break: break-all;
}

.update-badge {
  margin-left: 6px;
  padding: 0 6px;
  border-radius: 8px;
  font-size: 11px;
  font-weight: 500;
  color: #fff;
  background: var(--app-accent);
}

.bar {
  display: flex;
  margin-bottom: 10px;
}
.browser-cdp {
  display: flex;
  gap: 8px;
  width: 100%;
}
.proxy-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}
.proxy-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.proxy-row {
  display: flex;
  gap: 8px;
}
.proxy-name {
  flex: 0 0 120px;
}

.settings-page {
  max-width: 760px;
  padding-top: 4px;
}

.set-group {
  margin-bottom: 22px;
}

.set-group-title {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 8px 4px;
  font-size: 13px;
  font-weight: 600;
  color: var(--app-text-2);
  letter-spacing: 0.02em;
}

.set-card {
  background: var(--app-surface);
  border: 1px solid var(--app-border);
  border-radius: 12px;
  overflow: hidden;
}

.set-row {
  display: flex;
  align-items: center;
  gap: 24px;
  padding: 14px 18px;
}

.set-row + .set-row {
  border-top: 1px solid var(--app-border);
}

/* 从属于上一项（开启后才显示）：缩进并去掉分隔线 */
.set-row.sub {
  padding-top: 4px;
  padding-left: 34px;
  border-top: none;
}

.set-row.stack {
  flex-direction: column;
  align-items: stretch;
  gap: 8px;
}

.set-text {
  flex: 1;
  min-width: 0;
}

.set-label {
  font-size: 14px;
  font-weight: 500;
  color: var(--app-text);
}

.set-desc {
  margin-top: 3px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--app-text-2);
}

.set-control {
  flex-shrink: 0;
}

.set-control.wide {
  width: 260px;
}

.set-alert {
  width: 100%;
}

/* 提示框占满整行，和上面的标题左对齐，不跟从属项一起缩进 */
.set-row.sub:has(> .set-alert) {
  padding-left: 18px;
}

.num {
  width: 120px;
}

.save-bar {
  position: sticky;
  bottom: 12px;
  z-index: 5;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px 10px 18px;
  background: var(--app-surface);
  border: 1px solid var(--app-border);
  border-radius: 12px;
  box-shadow: 0 4px 16px rgb(0 0 0 / 8%);
}

.save-bar.dirty {
  border-color: color-mix(in srgb, var(--app-accent) 50%, var(--app-border));
}

.save-hint {
  flex: 1;
  font-size: 13px;
  color: var(--app-text-2);
}

.save-bar.dirty .save-hint {
  color: var(--app-accent);
  font-weight: 500;
}

@media (max-width: 767px) {
  .set-row {
    flex-wrap: wrap;
    gap: 10px;
    padding: 12px 14px;
  }

  .set-row.sub,
  .set-row.sub:has(> .set-alert) {
    padding-left: 14px;
  }

  .set-control.wide {
    width: 100%;
  }

  /* 单选按钮组放不下时换到下一行 */
  .set-control:has(.n-radio-group) {
    width: 100%;
  }

  .save-bar {
    bottom: calc(64px + env(safe-area-inset-bottom));
  }
}
</style>
