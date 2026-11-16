import assert from 'node:assert/strict';
import { readFile, mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(new URL('../package.json', import.meta.url));
const { build } = createRequire(require.resolve('vite'))('esbuild');
const { parse, compileScript, compileStyleAsync } = require('vue/compiler-sfc');
const { chromium } = require(process.argv[2] || 'playwright');
const mobile = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const output = path.resolve(mobile, 'target/agent-datasource-smoke');
const filename = path.join(mobile, 'src/views/agent/index.vue');
const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
const scopeId = 'data-v-agent-datasource-smoke';
const script = compileScript(descriptor, { id: scopeId, inlineTemplate: true, genDefaultAs: 'Agent' });
const style = await compileStyleAsync({
  id: scopeId,
  filename,
  source: descriptor.styles[0].content,
  scoped: true,
  preprocessLang: 'less',
  preprocessCustomRequire: (name) => require(name),
});
assert.deepEqual(style.errors, []);
await mkdir(output, { recursive: true });

const api = `
  const state = () => window.__agentTest;
  export const getAiAgentDatasources = async () => {
    if (state().sourceError) throw new Error('offline');
    return structuredClone(state().sources);
  };
  export const getAiAgentSessions = async () => state().sessions;
  export const getAiAgentMessages = async (id) => state().messages[id] || [];
  export const deleteAiAgentSession = async () => {};
  export const cancelAiAgentChat = async () => {};
  export const exportAiAgentResult = async (...args) => {
    state().exports.push(args);
    return new Blob(['test'], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
  };
  export const streamAiAgent = async (request) => {
    state().requests.push(JSON.parse(JSON.stringify(request)));
    if (state().holdRequest) await new Promise((resolve) => { state().releaseRequest = resolve; });
    const source = state().sources.find((item) => item.id === request.datasourceId);
    return {
      sessionId: request.sessionId || 'remote-' + state().requests.length,
      messageId: 'answer-' + state().requests.length,
      answer: '查询完成：' + (source?.name || '内置 CRM'),
      datasourceId: request.datasourceId,
      datasourceName: source?.name,
      sqlQueries: ['SELECT 1'],
    };
  };
  export const chatAiAgentWithAttachments = streamAiAgent;
`;
const fixture = await build({
  stdin: {
    contents: `
      import { createApp } from 'vue';
      import { ActionSheet, Icon, Switch, Field, Popup, Search, Empty, Loading } from 'vant';
      import Agent from './src/views/agent/index.vue';
      const app = createApp(Agent);
      for (const component of [ActionSheet, Icon, Switch, Field, Popup, Search, Empty, Loading]) app.use(component);
      app.mount('#app');
    `,
    resolveDir: mobile,
  },
  bundle: true,
  write: false,
  format: 'iife',
  platform: 'browser',
  alias: { '@lib/shared': path.resolve(mobile, '../lib-shared'), '@': path.join(mobile, 'src') },
  define: { 'process.env.NODE_ENV': '"test"' },
  plugins: [
    {
      name: 'mobile-agent-fixture',
      setup(builder) {
        const mocks = {
          '@/api/modules': api,
          'vue-router': 'export const useRouter = () => ({ push() {} });',
          '@lib/shared/hooks/useI18n': `
            import locale from ${JSON.stringify(path.join(mobile, 'src/views/agent/locale/zh-CN.ts'))};
            export const useI18n = () => ({ t: (key) => key === 'common.cancel' ? '取消' : locale[key] || key });
          `,
          '@/enums/routeEnum': `
            export const AgentRouteEnum = { AGENT_CHAT: 'agent' };
            export const CustomerRouteEnum = {};
            export const WorkbenchRouteEnum = { WORKBENCH_INDEX: 'workbench' };
          `,
          '@/components/pure/crm-page-wrapper/index.vue': `
            import { h } from 'vue';
            export default { setup(_, { slots }) { return () => h('div', { class: 'crm-page-content' }, slots.default?.()); } };
          `,
          '@/components/pure/crm-icon-font/index.vue': 'export default { render: () => null };',
        };
        builder.onResolve({ filter: /.*/ }, (args) => {
          if (args.path in mocks) return { path: args.path, namespace: 'fixture-mock' };
          if (args.path.startsWith('@lib/shared/components/')) {
            return { path: args.path, namespace: 'fixture-child' };
          }
          return undefined;
        });
        builder.onLoad({ filter: /.*/, namespace: 'fixture-mock' }, (args) => ({
          contents: mocks[args.path],
          loader: 'ts',
          resolveDir: mobile,
        }));
        builder.onLoad({ filter: /.*/, namespace: 'fixture-child' }, (args) => ({
          contents: args.path.endsWith('/ai-agent-result.vue')
            ? `import { h } from 'vue'; export default { emits: ['action', 'continue'], setup(_, { emit }) {
                return () => h('div', [
                  h('button', { onClick: () => emit('action', 'ANALYSIS') }, '分析'),
                  h('button', { onClick: () => emit('continue') }, '继续查看'),
                ]);
              } };`
            : 'export default { render: () => null };',
          resolveDir: mobile,
        }));
        builder.onLoad({ filter: /views[\\/]agent[\\/]index\.vue$/ }, () => ({
          contents: `import { ref, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue';
            ${script.content}
            Agent.__scopeId = '${scopeId}'; export default Agent;`,
          loader: 'ts',
          resolveDir: path.dirname(filename),
        }));
      },
    },
  ],
});
const vantCss = await readFile(path.join(path.dirname(require.resolve('vant')), 'index.css'), 'utf8');
const makeSource = (id, name, selectedTables = ['customers']) => ({ id, name, selectedTables, revision: 1 });
const sources = [
  makeSource('mls', 'MLS 外部数据库'),
  makeSource('sales', '销售分析数据库名称很长时应在手机上完整查看并正常选择'),
  makeSource('draft', '未完成选表的数据源', []),
];
const storedAnswer = (id, name) => ({
  id: `history-${id}-answer`,
  role: 'assistant',
  content: `历史查询：${name}`,
  evidenceJson: JSON.stringify({ response: { datasourceId: id, datasourceName: name, answer: `历史查询：${name}` } }),
});
const browser = await chromium.launch({
  executablePath: process.env.AGENT_TEST_CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe',
  headless: true,
});
const errors = [];
let activePage;
try {
  for (const width of [320, 390, 1440]) {
    const page = await browser.newPage({ viewport: { width, height: 850 } });
    activePage = page;
    page.on('pageerror', (error) => errors.push(error.message));
    await page.route('http://agent.test/**', (route) =>
      route.fulfill({
        contentType: 'text/html',
        body: '<!doctype html><html><head><meta charset="UTF-8"></head><body><div id="app"></div></body></html>',
      })
    );
    await page.goto('http://agent.test/');
    await page.evaluate(
      ({ sources, answer }) => {
        window.__agentTest = {
          sources,
          requests: [],
          exports: [],
          sessions: [
            { id: 'history-mls', title: 'MLS 历史聊天' },
            { id: 'history-missing', title: '已删除数据源的聊天' },
          ],
          messages: { 'history-mls': [answer], 'history-missing': [] },
        };
      },
      { sources, answer: storedAnswer('mls', 'MLS 外部数据库') }
    );
    await page.addStyleTag({
      content: `${vantCss}\n${style.code}\n
      :root { --primary-8:#00a5ad; --primary-7:#f0fbfc; --text-n2:#303740; --text-n3:#606875;
        --text-n4:#89919b; --text-n7:#d4d9df; --text-n8:#edf0f3; --text-n9:#f8fafb; --text-n10:#fff; }
      * { box-sizing: border-box; } body { margin:0; font-family:Arial,sans-serif; }
      .crm-page-content { height:100vh; }`,
    });
    await page.addScriptTag({ content: fixture.outputFiles[0].text });
    const picker = page.getByRole('button', { name: '选择数据源', exact: true });
    await picker.filter({ hasText: 'MLS 外部数据库' }).waitFor();
    assert.equal(await page.getByText('近 30 天', { exact: true }).count(), 0);
    assert.equal(await page.getByRole('button', { name: '配置', exact: true }).count(), 0);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));

    await picker.click();
    await page.getByRole('option', { name: 'MLS 外部数据库', exact: true }).waitFor();
    assert.equal(await page.getByRole('option', { name: '未完成选表的数据源' }).count(), 0);
    await page.getByPlaceholder('搜索数据源').fill('销售');
    assert.equal(await page.getByRole('option').count(), 1);
    await page.getByRole('option').first().scrollIntoViewIfNeeded();
    await page.screenshot({ path: path.join(output, `picker-${width}.png`) });
    await page.getByRole('option', { name: sources[1].name, exact: true }).click();
    const input = page.getByPlaceholder('有问题，尽管问');
    await input.fill('查询销售客户');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await page.getByText(`查询完成：${sources[1].name}`, { exact: true }).waitFor();
    let requests = await page.evaluate(() => window.__agentTest.requests);
    assert.equal(requests[0].datasourceId, 'sales');
    assert.equal(requests[0].sessionId, undefined, 'Changing source starts a new session');
    assert.equal('timeRange' in requests[0], false, 'No hidden date range is sent');
    await page.getByRole('button', { name: '分析', exact: true }).click();
    await page.waitForFunction(() => window.__agentTest.requests.length === 2);
    requests = await page.evaluate(() => window.__agentTest.requests);
    assert.equal(requests[1].action, 'ANALYSIS');
    assert.equal(requests[1].datasourceId, 'sales');
    assert.equal(requests[1].referenceMessageId, 'answer-1');
    await page.getByRole('button', { name: '继续查看', exact: true }).first().click();
    await page.waitForFunction(() => window.__agentTest.requests.length === 3);
    requests = await page.evaluate(() => window.__agentTest.requests);
    assert.equal(requests[2].continueFromMessageId, 'answer-1');
    assert.equal(requests[2].datasourceId, 'sales');

    await picker.click();
    await page.getByRole('option', { name: '内置 CRM', exact: true }).click();
    await input.fill('查询内置 CRM 客户');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await page.getByText('查询完成：内置 CRM', { exact: true }).waitFor();
    requests = await page.evaluate(() => window.__agentTest.requests);
    assert.equal('datasourceId' in requests[3], false);
    assert.equal('timeRange' in requests[3], false);

    await page.locator('.agent-toolbar__button').click();
    await page.locator('.agent-history__select').filter({ hasText: 'MLS 历史聊天' }).click();
    await picker.filter({ hasText: 'MLS 外部数据库' }).waitFor();
    await input.fill('继续问这个数据源');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await page.getByText('查询完成：MLS 外部数据库', { exact: true }).waitFor();
    requests = await page.evaluate(() => window.__agentTest.requests);
    assert.equal(requests[4].datasourceId, 'mls');
    assert.equal(requests[4].sessionId, 'history-mls');
    await page.screenshot({ path: path.join(output, `chat-${width}.png`) });

    await page.evaluate(() => {
      window.__agentTest.sourceError = true;
    });
    await picker.click();
    await page.getByRole('alert').filter({ hasText: '数据源加载失败' }).waitFor();
    await page.evaluate(() => {
      window.__agentTest.sourceError = false;
      window.__agentTest.sources = window.__agentTest.sources.filter((source) => source.id !== 'mls');
    });
    await page.getByRole('button', { name: '刷新数据源', exact: true }).click();
    await page.getByRole('option', { name: '原数据源不可用', exact: true }).waitFor();
    assert.equal(await page.getByRole('option', { name: '原数据源不可用', exact: true }).isDisabled(), true);
    await page.getByRole('button', { name: '取消', exact: true }).click();
    await input.fill('不能悄悄换数据库');
    assert.equal(await page.getByRole('button', { name: '发送', exact: true }).isDisabled(), true);
    assert.equal((await page.evaluate(() => window.__agentTest.requests)).length, 5);
    console.log(
      `PASS ${width}px: source selection, search, request binding, history, actions, date removal and unavailable sources`
    );
    await page.close();
  }
  assert.deepEqual(errors, []);
} catch (error) {
  console.error('Browser errors:', errors);
  if (activePage && !activePage.isClosed()) {
    await activePage.screenshot({ path: path.join(output, 'failure.png') });
    await writeFile(path.join(output, 'failure.html'), await activePage.content());
  }
  throw error;
} finally {
  await browser.close();
}
