<template>
  <section class="skills">
    <header>
      <h1>技能</h1>
      <n-button quaternary aria-label="返回聊天" title="返回聊天" @click="emit('close')">
        <template #icon
          ><n-icon><CloseOutline /></n-icon
        ></template>
      </n-button>
    </header>
    <div class="skills-body">
      <div class="toolbar">
        <n-input v-model:value="search" placeholder="搜索技能、描述或触发词" clearable>
          <template #prefix
            ><n-icon><SearchOutline /></n-icon
          ></template>
        </n-input>
        <n-button quaternary aria-label="刷新技能" title="刷新技能" :loading="loading" :disabled="busy" @click="load()">
          <template #icon
            ><n-icon><RefreshOutline /></n-icon
          ></template>
        </n-button>
        <template v-if="canManage">
          <input ref="fileInput" hidden type="file" accept=".md" @change="importFile" />
          <n-button @click="fileInput?.click()">
            <template #icon
              ><n-icon><CloudUploadOutline /></n-icon
            ></template>
            导入 SKILL.md
          </n-button>
          <n-button type="primary" @click="edit()">
            <template #icon
              ><n-icon><AddOutline /></n-icon
            ></template>
            新建技能
          </n-button>
        </template>
      </div>
      <p class="help">
        当前数据源为「{{ currentName }}」。智能体会按问题语义选择技能并规划任务。也可勾选最多 {{ maxSkills }} 个技能，
        或用技能名指定组合，例如 <code>$one $two 问题</code> 或 <code>/one /two 问题</code>。
        <span v-if="canManage" class="sync-tip">
          默认组织与服务器上的 <code>skills/&lt;技能名&gt;/SKILL.md</code> 双向同步，其他组织使用独立目录。
          直接复制到服务器的新技能默认适用于全部数据源。网页只导入 SKILL.md，参考资料和模板需放入同一技能目录。
        </span>
      </p>
      <p v-if="stale" class="sync-warning" role="status">
        技能同步失败，仍显示上次加载的内容。
        <n-button text type="primary" :disabled="busy" @click="load()">重试</n-button>
      </p>
      <n-spin :show="loading">
        <n-result v-if="failed" status="error" title="技能加载失败">
          <template #footer><n-button @click="load()">重新加载</n-button></template>
        </n-result>
        <n-empty v-else-if="!loading && !filtered.length" :description="emptyText" class="empty">
          <template v-if="canManage && !search" #extra>
            <n-button type="primary" text @click="edit()">从销售趋势示例开始</n-button>
          </template>
        </n-empty>
        <div v-else class="skill-grid">
          <article
            v-for="{ info, item } in filtered"
            :key="item?.id || item?.skillPath || info.name"
            :class="{ selected: !item?.skillFileError && available(item) && selected.includes(info.name) }"
          >
            <div class="card-heading">
              <n-checkbox
                v-if="!item?.skillFileError && available(item)"
                :aria-label="'选择技能 ' + info.name"
                :checked="selected.includes(info.name)"
                :disabled="selected.length >= maxSkills && !selected.includes(info.name)"
                @update:checked="selectSkill(info.name, $event)"
              />
              <n-icon v-else :size="20" class="skill-icon"><BookOutline /></n-icon>
              <strong>${{ info.name }}</strong>
              <n-switch
                v-if="item?.id && !item.skillFileError"
                size="small"
                :value="item.enabled"
                :disabled="busy"
                :aria-label="'启用 ' + info.name"
                @update:value="toggle(item, $event)"
              />
            </div>
            <div v-if="item?.skillFileError" class="file-error">
              <strong>技能暂不可用</strong>
              <p>{{ item.skillFileError }}</p>
              修复目录中的 SKILL.md 后将自动重新加载。
            </div>
            <p v-else class="description">{{ info.description }}</p>
            <div v-if="!item?.skillFileError" class="tags">
              <n-tag v-if="info.manualOnly" size="small" :bordered="false">仅手动使用</n-tag>
              <template v-else-if="info.triggers.length">
                <n-tag v-for="word in info.triggers" :key="word" size="small" :bordered="false">{{ word }}</n-tag>
              </template>
              <n-tag v-else size="small" :bordered="false">语义匹配</n-tag>
            </div>
            <div v-if="item" class="scope">
              <div v-if="item.id">{{ scopeText(item) }}</div>
              <div v-if="item.skillPath" class="file-path">
                <code>skills/{{ item.skillPath }}</code>
                <n-button
                  size="tiny"
                  quaternary
                  title="复制相对路径"
                  aria-label="复制相对路径"
                  @click="copyPath(item.skillPath)"
                >
                  <template #icon
                    ><n-icon><CopyOutline /></n-icon
                  ></template>
                </n-button>
              </div>
            </div>
            <footer v-if="!item || item.id">
              <n-button
                v-if="!item?.skillFileError"
                size="small"
                type="primary"
                secondary
                :disabled="!available(item)"
                @click="emit('use', [info.name])"
              >
                {{ useLabel(item) }}
              </n-button>
              <template v-if="item">
                <n-button v-if="!item.skillFileError" size="small" quaternary @click="edit(item)">编辑</n-button>
                <n-button
                  size="small"
                  quaternary
                  :title="item.skillFileError ? '下载上次有效的 SKILL.md' : '下载 SKILL.md'"
                  :aria-label="item.skillFileError ? '下载上次有效的 SKILL.md' : '下载 SKILL.md'"
                  @click="download(item)"
                >
                  <template #icon
                    ><n-icon><DownloadOutline /></n-icon
                  ></template>
                  <template v-if="item.skillFileError">下载上次有效版本</template>
                </n-button>
                <n-popconfirm
                  v-if="canDelete && (!item.skillFileError || item.skillFileMissing)"
                  :positive-text="item.skillFileError ? '清理' : '删除'"
                  negative-text="取消"
                  @update:show="confirming = $event"
                  @positive-click="remove(item)"
                >
                  <template #trigger>
                    <n-button
                      size="small"
                      quaternary
                      :title="item.skillFileError ? '清理记录' : '删除技能'"
                      :aria-label="item.skillFileError ? '清理记录' : '删除技能'"
                      :disabled="busy"
                    >
                      <template #icon
                        ><n-icon><TrashOutline /></n-icon
                      ></template>
                    </n-button>
                  </template>
                  <template v-if="item.skillFileError"
                    >清理后，CRM 将删除 {{ info.name }} 的上次有效版本及生效范围。建议先下载备份。确认清理？</template
                  >
                  <template v-else
                    >删除技能 {{ info.name }} 将同步移除对应的 SKILL.md，保留文件夹中的其他文件。确认删除？</template
                  >
                </n-popconfirm>
              </template>
            </footer>
          </article>
        </div>
      </n-spin>
    </div>
    <div v-if="selected.length" class="selection">
      <span aria-live="polite">已选 {{ selected.length }}/{{ maxSkills }}</span>
      <n-button quaternary size="small" @click="selected = []">清空</n-button>
      <n-button type="primary" size="small" @click="emit('use', selected)">用所选技能提问</n-button>
    </div>
    <n-drawer v-model:show="editing" width="min(640px, 100vw)" :mask-closable="false" :close-on-esc="!busy">
      <n-drawer-content v-if="draft" :title="draft.id ? '编辑技能' : '添加技能'" :closable="!busy">
        <p class="hint">
          填写名称 <code>name</code>、用途 <code>description</code> 和正文。可用 <code>triggers</code> 补充触发词， 用
          <code>disable-model-invocation: true</code> 限制为手动调用。
        </p>
        <n-input
          v-model:value="draft.content"
          type="textarea"
          aria-label="技能正文"
          :rows="15"
          :maxlength="12000"
          show-count
          placeholder="粘贴 SKILL.md 内容"
          class="markdown"
        />
        <p class="hint resource-hint">
          在正文中注明参考资料和 Excel 模板的相对路径与使用条件，例如 <code>references/规则.md</code> 和
          <code>assets/报表.xlsx</code>。文件需放在服务器的技能目录下。选中模板后可在查询结果中按模板导出 Excel。
          调用外部 API 或 MCP 工具需在 YAML 中声明 <code>tools: [工具名]</code> 并由服务器授权。技能不会运行脚本。
        </p>
        <div class="scope-heading">
          <strong>生效数据源</strong>
          <n-checkbox v-model:checked="draft.allDatasources">全部数据源</n-checkbox>
        </div>
        <n-select
          v-if="!draft.allDatasources"
          v-model:value="draft.datasourceIds"
          multiple
          filterable
          :options="sourceOptions"
          placeholder="选择生效数据源"
        />
        <div class="scope-heading">
          <strong>启用技能</strong>
          <n-switch v-model:value="draft.enabled" aria-label="启用技能" />
        </div>
        <p class="hint"
          >启用后，组织内可以访问所选数据源的问数用户都能使用此技能。请先核对内容，勿填写密钥或客户隐私。</p
        >
        <p v-if="formError" role="alert" class="form-error">{{ formError }}</p>
        <template #footer>
          <n-button :disabled="busy" @click="editing = false">取消</n-button>
          <n-button type="primary" :loading="busy" class="save" @click="save">保存技能</n-button>
        </template>
      </n-drawer-content>
    </n-drawer>
  </section>
</template>

<script setup lang="ts">
  import { computed, onMounted, ref, watch } from 'vue';
  import { useClipboard, useEventListener, useIntervalFn } from '@vueuse/core';
  import {
    NButton,
    NCheckbox,
    NDrawer,
    NDrawerContent,
    NEmpty,
    NIcon,
    NInput,
    NPopconfirm,
    NResult,
    NSelect,
    NSpin,
    NSwitch,
    NTag,
    useMessage,
  } from 'naive-ui';
  import {
    AddOutline,
    BookOutline,
    CloseOutline,
    CloudUploadOutline,
    CopyOutline,
    DownloadOutline,
    RefreshOutline,
    SearchOutline,
    TrashOutline,
  } from '@vicons/ionicons5';

  import type { AiAgentDatasourceItem } from '@lib/shared/api/modules/aiAgent';
  import type { AiAgentSkill, QueryKnowledgeItem } from '@lib/shared/api/modules/queryKnowledge';

  import {
    deleteQueryKnowledge,
    enableQueryKnowledge,
    getAiAgentSkills,
    getQueryKnowledge,
    saveQueryKnowledge,
  } from '@/api/modules';
  import { hasAnyPermission } from '@/utils/permission';

  const props = defineProps<{ sources: AiAgentDatasourceItem[]; datasourceId: string }>();
  const emit = defineEmits<{ close: []; use: [names: string[]] }>();
  const message = useMessage();
  const { copy } = useClipboard({ legacy: true });
  const canManage = computed(() => hasAnyPermission(['AGENT:UPDATE']));
  const canDelete = computed(() => hasAnyPermission(['AGENT:DELETE']));
  const rows = ref<{ info: AiAgentSkill; item?: QueryKnowledgeItem }[]>([]);
  const loading = ref(false);
  const failed = ref(false);
  const stale = ref(false);
  const confirming = ref(false);
  const busy = ref(false);
  const editing = ref(false);
  const fileInput = ref<HTMLInputElement | null>(null);
  const draft = ref<QueryKnowledgeItem>();
  const formError = ref('');
  const search = ref('');
  const maxSkills = 5;
  const selected = ref<string[]>([]);
  const sourceId = computed(() => props.datasourceId || 'CRM');
  const sourceOptions = computed(() => [
    { label: '内置 CRM', value: 'CRM' },
    ...props.sources.map((s) => ({ label: s.name, value: s.id })),
  ]);
  function sourceName(id: string) {
    return sourceOptions.value.find((s) => s.value === id)?.label || '数据源不可用';
  }
  const currentName = computed(() => sourceName(sourceId.value));
  const filtered = computed(() =>
    rows.value.filter(({ info }) =>
      [info.name, info.description, ...info.triggers].some((s) =>
        s.toLowerCase().includes(search.value.trim().toLowerCase())
      )
    )
  );
  const emptyText = computed(() => {
    if (search.value) return '没有找到匹配的技能';
    return canManage.value ? '还没有技能，可以直接导入 SKILL.md 文件' : '当前数据源暂无可用技能';
  });

  function scopeText(item: QueryKnowledgeItem) {
    return item.allDatasources ? '全部数据源' : item.datasourceIds.map(sourceName).join('、');
  }

  async function copyPath(path: string) {
    try {
      await copy(`skills/${path}`);
      message.success('相对路径已复制');
    } catch {
      message.warning('请选中路径后手动复制');
    }
  }

  function managedRow(item: QueryKnowledgeItem) {
    const path = item.skillPath?.replaceAll('\\', '/');
    const relative =
      path && !path.includes(':') && path.split('/').every((part) => part && part !== '.' && part !== '..');
    // New invalid files have no stored item or parsed metadata yet.
    const info = item.skill ?? { name: item.name, description: '', triggers: [], manualOnly: false };
    return { info, item: { ...item, skillPath: relative ? path : undefined } };
  }

  function available(item?: QueryKnowledgeItem) {
    return !item || (item.enabled && (item.allDatasources || item.datasourceIds.includes(sourceId.value)));
  }

  function useLabel(item?: QueryKnowledgeItem) {
    if (item && !item.enabled) return '已停用';
    return available(item) ? '用于提问' : '其他数据源';
  }

  function selectSkill(name: string, checked: boolean) {
    if (!checked) selected.value = selected.value.filter((entry) => entry !== name);
    else if (selected.value.length < maxSkills && !selected.value.includes(name)) selected.value.push(name);
  }

  watch(rows, (current) => {
    selected.value = selected.value.filter((name) =>
      current.some(({ info, item }) => info.name === name && !item?.skillFileError && available(item))
    );
  });

  let loadId = 0;
  let pending = false;
  let retryAfter = 0;
  const interacting = computed(() => busy.value || editing.value || confirming.value);

  async function load(background = false) {
    if (background && (document.hidden || interacting.value || pending)) return;
    const id = ++loadId;
    pending = true;
    loading.value = !background;
    try {
      const data = canManage.value
        ? (await getQueryKnowledge('SKILL')).filter((item) => item.skill || item.skillFileError).map(managedRow)
        : (await getAiAgentSkills(props.datasourceId || undefined)).map((info) => ({ info }));
      if (id !== loadId || (background && interacting.value)) return;
      rows.value = data;
      failed.value = false;
      stale.value = false;
      retryAfter = 0;
    } catch {
      if (id !== loadId) return;
      retryAfter = Date.now() + 60000;
      stale.value = rows.value.length > 0;
      failed.value = !stale.value;
    } finally {
      if (id === loadId) {
        pending = false;
        loading.value = false;
      }
    }
  }

  const example = `---
name: sales-trend
description: 按月统计销售额，分析销售趋势及环比变化。
triggers: [销售趋势, 月度销售额]
---

按自然月汇总销售额，按月份升序展示，明确金额单位。
优先使用已确认的销售订单，排除已取消或作废的订单。缺少状态或金额口径时，先询问用户。
分析时标明最高和最低月份。上月金额为零或缺少可比数据时，不计算环比增长率。`;

  function edit(item?: QueryKnowledgeItem, content = example) {
    formError.value = '';
    draft.value = item
      ? { ...item, datasourceIds: [...item.datasourceIds] }
      : {
          kind: 'SKILL',
          name: '',
          content,
          synonyms: [],
          enabled: true,
          revision: 0,
          allDatasources: false,
          datasourceIds: [sourceId.value],
        };
    editing.value = true;
  }

  async function importFile() {
    const input = fileInput.value;
    const file = input?.files?.[0];
    if (!input || !file) return;
    input.value = '';
    if (!file.name.toLowerCase().endsWith('.md') || file.size > 48000) {
      message.error('请选择不超过 12000 字符的 UTF-8 Markdown 文件');
      return;
    }
    try {
      const text = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer());
      if (!text.trim() || text.length > 12000) {
        message.error('SKILL.md 不能为空或超过 12000 字符');
        return;
      }
      edit(undefined, text);
    } catch {
      message.error('无法读取文件，请使用 UTF-8 编码');
    }
  }

  function download(item: QueryKnowledgeItem) {
    const link = document.createElement('a');
    link.href = URL.createObjectURL(new Blob([item.content], { type: 'text/markdown;charset=utf-8' }));
    link.download = 'SKILL.md';
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 1000);
  }

  async function save() {
    const item = draft.value;
    if (!item || busy.value) return;
    if (!item.content.trim() || (!item.allDatasources && !item.datasourceIds.length)) {
      formError.value = '请填写技能内容并选择生效数据源';
      return;
    }
    busy.value = true;
    formError.value = '';
    try {
      await saveQueryKnowledge(item);
      editing.value = false;
      search.value = '';
      message.success('技能已保存');
      await load();
    } catch (e) {
      formError.value = (e as Error)?.message || '保存失败，请检查 SKILL.md 格式和技能名称是否重复';
    } finally {
      busy.value = false;
    }
  }

  async function change(operation: () => Promise<unknown>) {
    busy.value = true;
    try {
      await operation();
      await load();
    } catch {
      message.error('操作失败，请刷新后重试');
    } finally {
      busy.value = false;
    }
  }

  async function toggle(item: QueryKnowledgeItem, enabled: boolean) {
    await change(() => enableQueryKnowledge(item, enabled));
  }

  async function remove(item: QueryKnowledgeItem) {
    await change(() => deleteQueryKnowledge([item]));
  }

  onMounted(() => load());
  watch(sourceId, () => {
    rows.value = [];
    load();
  });
  watch(editing, (open) => {
    if (!open) load(true);
  });
  useEventListener(window, 'focus', () => load(true));
  useEventListener(document, 'visibilitychange', () => load(true));
  useIntervalFn(() => {
    if (Date.now() >= retryAfter) load(true);
  }, 15000);
</script>

<style scoped lang="less">
  .skills {
    display: flex;
    min-width: 0;
    min-height: 0;
    color: var(--text-n1);
    background: var(--text-n9);
    flex-direction: column;
  }
  header,
  .toolbar,
  .card-heading,
  .tags,
  footer,
  .scope-heading {
    display: flex;
    align-items: center;
    gap: 10px;
  }
  header {
    justify-content: space-between;
    padding: 14px 24px;
    border-bottom: 1px solid var(--text-n8);
    background: var(--text-n10);
  }
  h1 {
    margin: 0;
    font-size: 18px;
    font-weight: 600;
  }
  .skills-body {
    overflow: auto;
    padding: 24px;
    min-height: 0;
    flex: 1;
  }
  .selection {
    display: flex;
    align-items: center;
    padding: 12px 16px;
    border-top: 1px solid var(--text-n8);
    background: var(--text-n10);
    flex-wrap: wrap;
    gap: 8px;
  }
  .selection span {
    margin-right: auto;
    font-size: 13px;
  }
  .toolbar {
    flex-wrap: wrap;
  }
  .toolbar .n-input {
    max-width: 360px;
    flex: 1 1 180px;
  }
  .toolbar .n-button:first-of-type {
    margin-right: auto;
  }
  .help,
  .hint {
    margin: 14px 0 20px;
    font-size: 13px;
    color: var(--text-n3);
    line-height: 1.7;
  }
  .hint {
    margin: 0 0 12px;
  }
  .resource-hint {
    margin-top: 12px;
  }
  .sync-tip {
    display: block;
    margin-top: 6px;
  }
  .sync-warning {
    margin-bottom: 12px;
    font-size: 13px;
    color: var(--text-n2);
  }
  .empty {
    padding: 80px 0;
  }
  .skill-grid {
    display: grid;
    gap: 16px;
    grid-template-columns: repeat(auto-fill, minmax(min(320px, 100%), 1fr));
  }
  article {
    display: flex;
    padding: 18px;
    min-width: 0;
    border: 1px solid var(--text-n8);
    border-radius: 12px;
    background: var(--text-n10);
    flex-direction: column;
    overflow-wrap: anywhere;
  }
  .card-heading strong {
    flex: 1;
    font-size: 16px;
  }
  article.selected {
    border-color: var(--primary-5);
    box-shadow: inset 0 0 0 1px var(--primary-5);
  }
  .skill-icon,
  code {
    color: var(--text-n1);
  }
  code {
    display: inline-block;
    padding: 0 5px;
    border: 1px solid var(--text-n8);
    border-radius: 4px;
    background: var(--text-n10);
  }
  .description {
    margin: 12px 0;
    line-height: 1.65;
    color: var(--text-n2);
  }
  .tags {
    flex-wrap: wrap;
    gap: 6px;
    margin-bottom: 16px;
  }
  .tags :deep(.n-tag) {
    max-width: 100%;
  }
  .tags :deep(.n-tag__content) {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .scope {
    margin: auto 0 12px;
    font-size: 12px;
    color: var(--text-n3);
  }
  .file-path {
    display: flex;
    align-items: center;
    gap: 4px;
    margin-top: 6px;
  }
  .file-path code {
    min-width: 0;
    line-height: 1.6;
    user-select: all;
  }
  .file-error {
    margin: 12px 0;
    font-size: 13px;
    line-height: 1.65;
    color: var(--text-n2);
  }
  .file-error strong {
    color: #c43737;
  }
  .file-error p {
    margin: 4px 0;
  }
  footer {
    margin-top: auto;
    padding-top: 14px;
    border-top: 1px solid var(--text-n8);
    gap: 4px;
    flex-wrap: wrap;
  }
  .scope + footer {
    margin-top: 0;
  }
  footer .n-button:first-child {
    margin-right: auto;
  }
  .scope-heading {
    justify-content: space-between;
    margin: 20px 0 12px;
  }
  .markdown :deep(textarea) {
    font-family: Consolas, monospace;
    line-height: 1.65;
  }
  .form-error {
    color: #c43737;
  }
  .save {
    margin-left: 10px;
  }
  @media (max-width: 768px) {
    header,
    .skills-body {
      padding: 14px;
    }
    .toolbar .n-input {
      max-width: none;
      flex-basis: calc(100% - 60px);
    }
    .toolbar .n-button:first-of-type {
      margin-right: 0;
    }
  }
</style>
