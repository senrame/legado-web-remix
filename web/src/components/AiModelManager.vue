<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NButton, NEmpty, NForm, NFormItem, NInput, NInputNumber, NModal, NRadioButton, NRadioGroup, NSelect, NSpace, NSwitch, NTag, useDialog, useMessage } from 'naive-ui'
import { aiApi, type AiApiFormat, type AiModel, type AiModelInput } from '@/api'
import { t } from '@/i18n'

const models = ref<AiModel[]>([])
const loading = ref(false)
const show = ref(false)
const editing = ref<number | null>(null)
const saving = ref(false)
const testing = ref(new Set<number>())
const message = useMessage()
const dialog = useDialog()
const blank = (): AiModelInput => ({
  name: '',
  baseUrl: '',
  model: '',
  apiKey: '',
  temperature: null,
  maxTokens: null,
  apiFormat: 'chat_completions',
  stream: true,
  reasoningEffort: null,
})
const fetchedModels = ref<string[]>([])
const fetchingModels = ref(false)
const fetchError = ref('')
let fetchRequest = 0
const form = ref(blank())
const providers: { value: string; label: string; baseUrl: string; model: string; apiFormat: AiApiFormat }[] = [
  { value: 'openai', label: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: '', apiFormat: 'responses' },
  { value: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com', model: 'deepseek-flash', apiFormat: 'chat_completions' },
  { value: 'openrouter', label: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1', model: '', apiFormat: 'chat_completions' },
  { value: 'siliconflow', label: '硅基流动', baseUrl: 'https://api.siliconflow.cn/v1', model: 'deepseek-ai/DeepSeek-V4-Flash', apiFormat: 'chat_completions' },
  { value: 'kilo', label: 'Kilo Gateway', baseUrl: 'https://ai-gateway.kilo.ai/api/v1', model: '', apiFormat: 'chat_completions' },
]
const reasoningOptions = computed(() => [
  { label: t('最小（minimal）'), value: 'minimal' },
  { label: t('低（low）'), value: 'low' },
  { label: t('中（medium）'), value: 'medium' },
  { label: t('高（high）'), value: 'high' },
  { label: t('极高（xhigh）'), value: 'xhigh' },
])
const modelOptions = computed(() => {
  const values = [providers.find((item) => item.value === provider.value)?.model, ...fetchedModels.value]
  if (form.value.model) values.push(form.value.model)
  return [...new Set(values.filter(Boolean))].map((value) => ({ label: value, value }))
})
const provider = ref('custom')
function selectProvider(value: string) {
  provider.value = value
  clearFetchedModels()
  const preset = providers.find((item) => item.value === value)
  if (!preset) return
  form.value.baseUrl = preset.baseUrl
  form.value.model = preset.model
  form.value.apiFormat = preset.apiFormat
  if (!form.value.name) form.value.name = preset.label
}
function invalidateFetch() {
  fetchRequest++
  fetchingModels.value = false
}
function clearFetchedModels() {
  invalidateFetch()
  fetchedModels.value = []
  fetchError.value = ''
}
async function fetchModels() {
  const baseUrl = form.value.baseUrl.trim()
  if (!baseUrl) { fetchError.value = t('请先填写 API 基础地址'); return }
  const apiKey = form.value.apiKey.trim()
  const id = editing.value
  const request = ++fetchRequest
  fetchingModels.value = true
  fetchError.value = ''
  try {
    const list = await aiApi.fetchModels({ baseUrl, ...(apiKey ? { apiKey } : {}), ...(id !== null ? { id } : {}) })
    if (request !== fetchRequest || !show.value || form.value.baseUrl.trim() !== baseUrl || form.value.apiKey.trim() !== apiKey || editing.value !== id) return
    fetchedModels.value = list
    if (!list.length) { fetchError.value = t('未获取到模型，请手动填写'); message.warning(fetchError.value) }
  } catch (e) {
    if (request !== fetchRequest) return
    fetchError.value = e instanceof Error ? e.message : t('获取模型列表失败')
    message.error(fetchError.value)
  } finally {
    if (request === fetchRequest) fetchingModels.value = false
  }
}
watch(() => form.value.baseUrl, clearFetchedModels)
watch([() => form.value.apiKey, editing], invalidateFetch)
watch(show, (open) => { if (open) invalidateFetch(); else clearFetchedModels() })

async function load() {
  loading.value = true
  try { models.value = await aiApi.list() }
  catch (e) { if (e instanceof Error) message.error(e.message); else throw e }
  finally { loading.value = false }
}
onMounted(load)

function edit(model?: AiModel) {
  clearFetchedModels()
  editing.value = model?.id ?? null
  form.value = model ? {
    name: model.name,
    baseUrl: model.baseUrl,
    model: model.model,
    apiKey: '',
    temperature: model.temperature,
    maxTokens: model.maxTokens,
    apiFormat: model.apiFormat ?? 'chat_completions',
    stream: model.stream ?? true,
    reasoningEffort: model.reasoningEffort ?? null,
  } : blank()
  provider.value = model ? providers.find((item) => item.baseUrl === model.baseUrl.replace(/\/$/, ''))?.value ?? 'custom' : 'deepseek'
  if (!model) selectProvider('deepseek')
  show.value = true
}
async function save() {
  saving.value = true
  try {
    await aiApi.save(editing.value, form.value)
    form.value.apiKey = ''
    show.value = false
    await load()
  } catch (e) { if (e instanceof Error) message.error(e.message); else throw e }
  finally { saving.value = false }
}
async function test(id: number) {
  if (testing.value.has(id)) return
  testing.value.add(id)
  try { await aiApi.test(id); message.success(t('连接成功')) }
  catch (e) { if (e instanceof Error) message.error(e.message); else throw e }
  finally { testing.value.delete(id) }
}
function remove(model: AiModel) {
  dialog.warning({
    title: t('删除 AI 模型'), content: t('确定删除「{0}」？', [model.name]),
    positiveText: t('删除'), negativeText: t('取消'),
    onPositiveClick: async () => {
      try { await aiApi.remove(model.id); await load() }
      catch (e) { if (e instanceof Error) message.error(e.message); else throw e }
    },
  })
}
</script>

<template>
  <p class="muted">{{ t('模型和密钥仅自己可用。请求由服务器发送，密钥保存后不再返回。') }}</p>
  <n-space><n-button type="primary" @click="edit()">{{ t('添加模型') }}</n-button><n-button :loading="loading" @click="load">{{ t('刷新') }}</n-button></n-space>
  <n-empty v-if="!loading && !models.length" :description="t('尚未添加 AI 模型')" style="padding: 20px 0" />
  <div v-for="model in models" :key="model.id" class="model-row">
    <div class="model-info">
      <div class="model-title">
        <strong>{{ model.name }}</strong>
        <n-tag size="small" :bordered="false" :type="model.apiFormat === 'responses' ? 'info' : 'default'">
          {{ model.apiFormat === 'responses' ? 'Responses' : 'Chat' }}
        </n-tag>
        <n-tag size="small" :bordered="false">
          {{ model.stream === false ? t('非流式') : t('流式') }}
        </n-tag>
        <n-tag v-if="model.reasoningEffort" size="small" :bordered="false">
          {{ t('推理：{0}', [model.reasoningEffort]) }}
        </n-tag>
      </div>
      <div class="muted">{{ model.model }} · {{ model.baseUrl }}</div>
    </div>
    <n-space :size="8" wrap>
      <n-button :loading="testing.has(model.id)" @click="test(model.id)">{{ t('测试连接') }}</n-button>
      <n-button @click="edit(model)">{{ t('编辑') }}</n-button>
      <n-button type="error" secondary @click="remove(model)">{{ t('删除') }}</n-button>
    </n-space>
  </div>
  <n-modal v-model:show="show" preset="card" :title="editing === null ? t('添加模型') : t('编辑模型')" style="width: 540px; max-width: 94vw" :mask-closable="!saving" @after-leave="form.apiKey = ''">
    <n-form label-placement="top" @submit.prevent="save">
      <n-form-item :label="t('服务商')"><n-select :value="provider" :options="[...providers.map((item) => ({ value: item.value, label: item.value === 'siliconflow' ? t('硅基流动') : item.label })), { value: 'custom', label: t('自定义（OpenAI 兼容）') }]" :aria-label="t('服务商')" @update:value="selectProvider" /><template #feedback>{{ t('预设填写官方地址；模型标识可从服务商控制台复制，地址也可自行修改。') }}</template></n-form-item>
      <n-form-item :label="t('名称')"><n-input v-model:value="form.name" :input-props="{ 'aria-label': t('名称') }" /></n-form-item>
      <n-form-item :label="t('API 基础地址')"><n-input v-model:value="form.baseUrl" :input-props="{ 'aria-label': t('API 基础地址'), autocomplete: 'off', autocapitalize: 'none', spellcheck: false }" /><template #feedback>{{ t('填写兼容 OpenAI 的基础地址，例如 https://api.openai.com/v1') }}</template></n-form-item>
      <n-form-item :label="t('接口协议')">
        <n-radio-group v-model:value="form.apiFormat" name="ai-api-format">
          <n-radio-button value="chat_completions">Chat Completions</n-radio-button>
          <n-radio-button value="responses">Responses API</n-radio-button>
        </n-radio-group>
        <template #feedback>{{ t('多数兼容服务使用 Chat Completions；OpenAI 新版接口或仅支持 /responses 的网关请选择 Responses API。') }}</template>
      </n-form-item>
      <n-form-item :label="t('流式传输')">
        <div class="switch-row">
          <n-switch v-model:value="form.stream" :aria-label="t('流式传输')" />
          <span class="muted">{{ form.stream ? t('开启（推荐）') : t('关闭') }}</span>
        </div>
        <template #feedback>{{ t('开启后可实时显示模型思考与生成进度，并减少长耗时推理触发反向代理超时；如上游不兼容 SSE 可关闭。') }}</template>
      </n-form-item>
      <n-form-item :label="t('模型标识')">
        <n-select v-model:value="form.model" :options="modelOptions" filterable tag :placeholder="t('选择或输入模型标识')" :aria-label="t('模型标识')" />
        <template #feedback>
          <div class="model-fetch">
            <n-button size="small" :loading="fetchingModels" :disabled="fetchingModels" @click="fetchModels">{{ t('获取模型列表') }}</n-button>
            <span v-if="fetchError" class="fetch-error">{{ fetchError }}</span>
            <span v-else class="muted">{{ t('可从服务商获取模型列表，也可以手动输入。') }}</span>
          </div>
        </template>
      </n-form-item>
      <n-form-item :label="t('API 密钥')"><n-input v-model:value="form.apiKey" type="password" show-password-on="click" :input-props="{ 'aria-label': t('API 密钥'), autocomplete: 'new-password' }" /><template v-if="editing !== null" #feedback>{{ t('已保存密钥；留空保留原值') }}</template></n-form-item>
      <n-form-item :label="t('推理强度（可选）')">
        <n-select v-model:value="form.reasoningEffort" :options="reasoningOptions" clearable :placeholder="t('默认（不发送）')" :aria-label="t('推理强度（可选）')" />
        <template #feedback>{{ t('仅对支持推理强度参数的推理模型生效；普通模型请留空。') }}</template>
      </n-form-item>
      <n-form-item :label="t('温度（可选）')"><n-input-number v-model:value="form.temperature" :min="0" :max="2" :step="0.1" /><template #feedback>{{ t('推理模型建议留空，部分接口传入温度参数会被拒绝。') }}</template></n-form-item>
      <n-form-item :label="t('最大令牌数（可选）')"><n-input-number v-model:value="form.maxTokens" :min="1" :max="131072" :precision="0" /></n-form-item>
      <n-space justify="end"><n-button :disabled="saving" @click="show = false">{{ t('取消') }}</n-button><n-button type="primary" :loading="saving" attr-type="submit">{{ t('保存') }}</n-button></n-space>
    </n-form>
  </n-modal>
</template>

<style scoped>
.model-row { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; padding: 16px 0; border-bottom: 1px solid var(--app-border); }
.model-info { flex: 1 1 220px; min-width: 0; overflow-wrap: anywhere; }
.model-title { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 4px; }
.switch-row { display: flex; align-items: center; gap: 10px; }
.model-fetch { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.fetch-error { color: #d03050; }
@media (pointer: coarse) { :deep(.n-button) { min-height: 44px; } }
</style>
