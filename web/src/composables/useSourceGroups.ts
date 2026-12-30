import { computed, ref, watch, type Ref } from 'vue'
import type { DialogApi, MessageApi } from 'naive-ui'
import { sourceApi } from '@/api'
import type { SourceSummary } from '@/api/types'
import { t } from '@/i18n'

export type GroupSort = 'name' | 'countAsc' | 'countDesc'

const JUNK_GROUP_RE = /(失效|超时|错误|异常|失败|挂了|待修|测试|无效|废弃|校验|403|404)/i

/**
 * 书源分组：筛选选项、分组统计、分组改名/删除，以及批量勾选清理与合并。
 * sources 与筛选用的 group 由调用方提供，数据刷新交给 reload。
 */
export function useSourceGroups(options: {
  sources: Ref<SourceSummary[]>
  group: Ref<string | null>
  reload: () => Promise<void>
  message: MessageApi
  dialog: DialogApi
}) {
  const { sources, group, reload, message, dialog } = options

  const groups = computed(() => {
    const set = new Set<string>()
    sources.value.forEach((s) => s.bookSourceGroup?.split(/[,;，；]/).forEach((g) => g.trim() && set.add(g.trim())))
    return [...set].sort()
  })

  // ---------- 分组管理 ----------
  const showGroups = ref(false)
  const groupSearch = ref('')
  const groupSort = ref<GroupSort>('name')
  const selectedGroups = ref<Set<string>>(new Set())
  const groupBusy = ref(false)
  const showMergeGroup = ref(false)
  const mergeTarget = ref('')

  const groupStats = computed(() => {
    const map = new Map<string, { total: number; enabled: number; editable: number }>()
    sources.value.forEach((s) => {
      new Set((s.bookSourceGroup || '').split(/[,;，；]/).map((g) => g.trim()).filter(Boolean)).forEach((g) => {
        const st = map.get(g) ?? { total: 0, enabled: 0, editable: 0 }
        st.total++
        if (s.enabled) st.enabled++
        if (s.canEdit) st.editable++
        map.set(g, st)
      })
    })
    return [...map.entries()].sort((a, b) => a[0].localeCompare(b[0])).map(([name, st]) => ({ name, ...st }))
  })

  const filteredGroupStats = computed(() => {
    const k = groupSearch.value.trim().toLowerCase()
    const base = k ? groupStats.value.filter((g) => g.name.toLowerCase().includes(k)) : [...groupStats.value]
    if (groupSort.value === 'countAsc') return base.sort((a, b) => a.total - b.total || a.name.localeCompare(b.name))
    if (groupSort.value === 'countDesc') return base.sort((a, b) => b.total - a.total || a.name.localeCompare(b.name))
    return base.sort((a, b) => a.name.localeCompare(b.name))
  })

  const singleGroupCount = computed(() => groupStats.value.filter((g) => g.editable > 0 && g.total <= 1).length)
  const disabledGroupCount = computed(() => groupStats.value.filter((g) => g.editable > 0 && g.enabled === 0).length)
  const junkGroupCount = computed(() => groupStats.value.filter((g) => g.editable > 0 && JUNK_GROUP_RE.test(g.name)).length)

  watch(showGroups, (open) => {
    if (!open) {
      selectedGroups.value = new Set()
      renaming.value = null
      showMergeGroup.value = false
      groupSearch.value = ''
    }
  })

  watch(groupStats, (list) => {
    if (!selectedGroups.value.size) return
    const valid = new Set(list.filter((g) => g.editable > 0).map((g) => g.name))
    const next = new Set([...selectedGroups.value].filter((n) => valid.has(n)))
    if (next.size !== selectedGroups.value.size) selectedGroups.value = next
  })

  function toggleGroupSelect(name: string, checked: boolean) {
    const next = new Set(selectedGroups.value)
    if (checked) next.add(name)
    else next.delete(name)
    selectedGroups.value = next
  }

  function selectGroupsMatching(predicate: (g: { name: string; total: number; enabled: number; editable: number }) => boolean) {
    const matched = groupStats.value.filter((g) => g.editable > 0 && predicate(g)).map((g) => g.name)
    if (!matched.length) {
      message.info(t('没有符合条件的分组'))
      return
    }
    selectedGroups.value = new Set(matched)
  }

  function selectAllFilteredGroups() {
    const editable = filteredGroupStats.value.filter((g) => g.editable > 0).map((g) => g.name)
    const allSelected = editable.length > 0 && editable.every((n) => selectedGroups.value.has(n))
    const next = new Set(selectedGroups.value)
    if (allSelected) editable.forEach((n) => next.delete(n))
    else editable.forEach((n) => next.add(n))
    selectedGroups.value = next
  }

  function clearSelectedGroups() {
    selectedGroups.value = new Set()
  }

  const renaming = ref<string | null>(null)
  const renameInput = ref('')

  function groupChanged(r: { changed: number; skipped: number }) {
    if (r.skipped) message.warning(t('已修改 {0} 个书源，{1} 个公共书源无权修改', [r.changed, r.skipped]))
    else message.success(t('已修改 {0} 个书源', [r.changed]))
  }

  async function doRenameGroup() {
    const from = renaming.value
    const to = renameInput.value.trim()
    if (!from || !to || to === from) return
    if (/[,;，；]/.test(to)) {
      message.warning(t('分组名不能包含逗号或分号'))
      return
    }
    try {
      groupChanged(await sourceApi.renameGroup(from, to))
      renaming.value = null
      if (group.value === from) group.value = to
      await reload()
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : String(e))
    }
  }

  function deleteGroup(name: string) {
    dialog.warning({
      title: t('删除分组'),
      content: t('从书源中移除分组「{0}」？书源本身不会被删除。', [name]),
      positiveText: t('删除'),
      negativeText: t('取消'),
      onPositiveClick: async () => {
        try {
          groupChanged(await sourceApi.renameGroup(name, null))
          if (group.value === name) group.value = null
          await reload()
        } catch (e: unknown) {
          message.error(e instanceof Error ? e.message : String(e))
        }
      },
    })
  }

  function batchDeleteGroups() {
    const names = [...selectedGroups.value]
    if (!names.length) return
    dialog.warning({
      title: t('批量移除分组'),
      content: t('确定从书源中移除选中的 {0} 个分组？书源本身不会被删除。', [names.length]),
      positiveText: t('移除 ({0})', [names.length]),
      negativeText: t('取消'),
      onPositiveClick: async () => {
        groupBusy.value = true
        try {
          groupChanged(await sourceApi.batchGroups(names, 'remove'))
          if (group.value && selectedGroups.value.has(group.value)) group.value = null
          selectedGroups.value = new Set()
          await reload()
        } catch (e: unknown) {
          message.error(e instanceof Error ? e.message : String(e))
        } finally {
          groupBusy.value = false
        }
      },
    })
  }

  function openMergeGroup() {
    if (!selectedGroups.value.size) return
    mergeTarget.value = [...selectedGroups.value][0] ?? ''
    showMergeGroup.value = true
  }

  async function doMergeGroups() {
    const names = [...selectedGroups.value]
    const target = mergeTarget.value.trim()
    if (!names.length || !target) {
      message.warning(t('请输入目标分组名'))
      return false
    }
    if (/[,;，；]/.test(target)) {
      message.warning(t('分组名不能包含逗号或分号'))
      return false
    }
    groupBusy.value = true
    try {
      groupChanged(await sourceApi.batchGroups(names, 'merge', target))
      if (group.value && selectedGroups.value.has(group.value)) group.value = target
      selectedGroups.value = new Set()
      showMergeGroup.value = false
      await reload()
      return true
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : String(e))
      return false
    } finally {
      groupBusy.value = false
    }
  }

  return {
    groups,
    showGroups,
    groupStats,
    filteredGroupStats,
    groupSearch,
    groupSort,
    selectedGroups,
    groupBusy,
    singleGroupCount,
    disabledGroupCount,
    junkGroupCount,
    toggleGroupSelect,
    selectGroupsMatching,
    selectAllFilteredGroups,
    clearSelectedGroups,
    batchDeleteGroups,
    showMergeGroup,
    mergeTarget,
    openMergeGroup,
    doMergeGroups,
    renaming,
    renameInput,
    doRenameGroup,
    deleteGroup,
  }
}
