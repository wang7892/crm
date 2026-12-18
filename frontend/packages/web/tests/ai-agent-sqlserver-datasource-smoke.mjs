import assert from 'node:assert/strict';
import { readFile, mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(new URL('../package.json', import.meta.url));
const { build } = createRequire(require.resolve('vite'))('esbuild');
const { parse, compileScript, compileStyleAsync } = require('vue/compiler-sfc');
const { chromium } = require(process.argv[2] || 'playwright');
const web = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const output = path.join(web, 'target/agent-sqlserver-datasource-smoke');
const filename = path.join(web, 'src/views/agent/components/datasourceManager.vue');
const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
const scopeId = 'data-v-sqlserver-datasource-smoke';
const script = compileScript(descriptor, { id: scopeId, inlineTemplate: true, genDefaultAs: 'DatasourceManager' });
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
const fixture = await build({
  stdin: {
    contents: `
      import { createApp, h } from 'vue';
      import { NConfigProvider, NDialogProvider, NMessageProvider } from 'naive-ui';
      import DatasourceManager from './src/views/agent/components/datasourceManager.vue';
      createApp({ render: () => h(NConfigProvider, null, { default: () => h(NDialogProvider, null,
        { default: () => h(NMessageProvider, null, { default: () => h(DatasourceManager,
          { sources: window.__agentTest.sources, loading: false, error: '' }) }) }) }) }).mount('#app');
    `,
    resolveDir: web,
  },
  bundle: true,
  write: false,
  format: 'iife',
  platform: 'browser',
  alias: { '@': path.join(web, 'src'), '@lib/shared': path.resolve(web, '../lib-shared') },
  define: { 'process.env.NODE_ENV': '"test"' },
  plugins: [
    {
      name: 'sqlserver-datasource-fixture',
      setup(builder) {
        const mocks = {
          '@/api/modules': `
          const state = () => window.__agentTest;
          const capture = (kind, value) => state().requests.push({ kind, config: JSON.parse(JSON.stringify(value)) });
          export const getAiAgentDatasourceSchemas = async (config) => {
            capture('schemas', config);
            if (state().holdSchemas) return new Promise(resolve => { state().releaseSchemas = resolve; });
            return state().schemas;
          };
          export const testAiAgentDatasource = async (config) => {
            capture('test', config);
            if (state().holdTest) await new Promise(resolve => { state().releaseTest = resolve; });
          };
          export const getAiAgentDatasourceTables = async (config) => { capture('tables', config); return state().tables; };
          export const saveAiAgentDatasource = async (config) => { capture('save', config); return config; };
          export const deleteAiAgentDatasource = async () => {};
          export const uploadAiAgentDatasource = async () => { throw new Error('Unexpected upload'); };
        `,
          '@/utils/permission': 'export const hasAnyPermission = () => true;',
          '@/components/pure/crm-icon-font/index.vue': 'export default { render: () => null };',
        };
        builder.onResolve({ filter: /.*/ }, (args) =>
          args.path in mocks ? { path: args.path, namespace: 'fixture-mock' } : undefined
        );
        builder.onLoad({ filter: /.*/, namespace: 'fixture-mock' }, (args) => ({
          contents: mocks[args.path],
          loader: 'ts',
          resolveDir: web,
        }));
        builder.onLoad({ filter: /datasourceManager\.vue$/ }, () => ({
          contents: `${script.content}\nDatasourceManager.__scopeId = '${scopeId}'; export default DatasourceManager;`,
          loader: 'ts',
          resolveDir: path.dirname(filename),
        }));
      },
    },
  ],
});

const tables = [
  { name: 'orders', comment: '订单', columns: [{ name: 'id', type: 'int', comment: '' }] },
  {
    name: 'legacy_log',
    comment: '未选择的历史表',
    columns: [
      { name: 'id', type: 'int', comment: '' },
      { name: 'removed_column', type: 'int', comment: '' },
    ],
  },
];
const legacy = {
  id: 'legacy',
  name: '已有 SQL Server',
  type: 'SQLSERVER',
  host: 'db.example.com',
  port: 1433,
  database: 'erp',
  username: 'readonly',
  schema: 'dbo',
  ssl: false,
  revision: 1,
  selectedTables: ['orders'],
  tableCount: tables.length,
  tables,
  passwordConfigured: true,
};
const browser = await chromium.launch({
  executablePath: process.env.AGENT_TEST_CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe',
  headless: true,
});
const errors = [];
let activePage;
try {
  for (const width of [1440, 390]) {
    const page = await browser.newPage({ viewport: { width, height: width > 768 ? 1400 : 1000 } });
    activePage = page;
    page.on('pageerror', (error) => errors.push(error.message));
    await page.route('http://agent.test/**', (route) =>
      route.fulfill({
        contentType: 'text/html',
        body: '<!doctype html><html><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"></head><body><div id="app"></div></body></html>',
      })
    );
    await page.goto('http://agent.test/');
    await page.evaluate(
      ({ legacy, tables }) => {
        window.__agentTest = {
          sources: [legacy],
          tables,
          requests: [],
          schemas: ['dbo', 'sales'],
          holdSchemas: false,
          holdTest: false,
        };
      },
      { legacy, tables }
    );
    await page.addStyleTag({
      content: `${style.code}\n* { box-sizing:border-box } body { margin:0; font-family:Arial,sans-serif } #app { height:100vh }`,
    });
    await page.addScriptTag({ content: fixture.outputFiles[0].text });
    const input = (label) =>
      page
        .locator('.n-form-item')
        .filter({ has: page.getByText(label, { exact: true }) })
        .first()
        .locator('input')
        .first();
    const request = (kind) =>
      page.evaluate((kind) => window.__agentTest.requests.filter((r) => r.kind === kind).at(-1)?.config, kind);
    const selectSchema = async (value) => {
      await page.locator('.schema-field .n-base-selection').click();
      await page.locator('.n-base-select-option__content').getByText(value, { exact: true }).click();
      await page.locator('.n-base-select-menu').waitFor({ state: 'hidden' });
    };

    await page.getByRole('button', { name: '编辑连接', exact: true }).click();
    await input('连接超时（秒）').waitFor();
    assert.equal(await input('连接超时（秒）').inputValue(), '30');
    assert.equal(await input('连接池大小').inputValue(), '5');
    assert.equal(await input('密码').inputValue(), '');
    await page.getByRole('button', { name: '获取 Schema', exact: true }).click();
    await page.waitForFunction(() => window.__agentTest.requests.some((r) => r.kind === 'schemas'));
    assert.equal((await request('schemas')).password, '', 'Editing reuses the saved password at the API');
    await selectSchema('sales');
    await page.getByRole('checkbox', { name: '兼容低版本', exact: true }).check();
    await page.getByRole('switch').click();
    const beforeRejectedCombination = await page.evaluate(() => window.__agentTest.requests.length);
    for (const action of ['测试连接', '获取 Schema', '下一步']) {
      await page.getByRole('button', { name: action, exact: true }).click();
    }
    assert.equal(
      await page.evaluate(() => window.__agentTest.requests.length),
      beforeRejectedCombination,
      'Legacy mode with SSL must be rejected before any connection, Schema or table request'
    );
    await page
      .getByText('兼容低版本不能同时启用 SSL / TLS，请关闭兼容低版本后使用加密连接', { exact: true })
      .first()
      .waitFor();
    await page.getByRole('switch').click();
    await input('额外的数据库连接配置').fill('applicationName=CRM');
    await input('连接超时（秒）').fill('45');
    await input('连接超时（秒）').press('Tab');
    await input('连接池大小').fill('7');
    await input('连接池大小').press('Tab');
    await page.getByRole('button', { name: '测试连接', exact: true }).click();
    await page.locator('.test-success').waitFor();
    assert.equal((await request('test')).schema, 'sales');
    await input('连接池大小').fill('8');
    await input('连接池大小').press('Tab');
    assert.equal(await page.locator('.test-success').count(), 0, 'Connection changes reset the test status');
    await page.getByRole('button', { name: '下一步', exact: true }).click();
    await page.getByRole('button', { name: '保存', exact: true }).waitFor();
    const inspected = await request('tables');
    assert.equal(inspected.schema, 'sales');
    assert.equal(inspected.timeout, 45);
    assert.equal(inspected.poolSize, 8);
    assert.equal(inspected.lowVersion, true);
    assert.equal(
      await page.getByRole('checkbox', { name: 'legacy_log 未选择的历史表', exact: true }).isChecked(),
      false
    );
    await page.getByPlaceholder('表业务说明', { exact: true }).fill('订单业务说明');
    await page.getByPlaceholder('字段业务说明', { exact: true }).fill('订单主键');
    await page.getByRole('button', { name: '查看 legacy_log 的字段', exact: true }).click();
    await page.getByPlaceholder('表业务说明', { exact: true }).fill('历史表业务说明');
    await page.getByPlaceholder('字段业务说明', { exact: true }).first().fill('历史记录主键');
    await page.getByRole('button', { name: '保存', exact: true }).click();
    await page.waitForFunction(() => window.__agentTest.requests.some((r) => r.kind === 'save'));
    const saved = await request('save');
    for (const key of ['schema', 'timeout', 'poolSize', 'lowVersion', 'extraJdbc'])
      assert.equal(saved[key], inspected[key]);
    assert.deepEqual(saved.selectedTables, ['orders']);
    assert.deepEqual(
      saved.metadata.map((table) => table.name),
      ['orders', 'legacy_log'],
      'Metadata edits must preserve notes for both selected and unselected tables'
    );
    assert.equal(saved.metadata[0].comment, '订单业务说明');
    assert.equal(saved.metadata[0].columns[0].comment, '订单主键');
    assert.equal(saved.metadata[1].comment, '历史表业务说明');
    assert.equal(saved.metadata[1].columns.find((column) => column.name === 'id').comment, '历史记录主键');

    await page.getByRole('button', { name: '新建数据源', exact: true }).click();
    await page.getByRole('button', { name: 'SQL Server', exact: true }).click();
    await page.getByRole('button', { name: '下一步', exact: true }).click();
    await input('数据源名称').fill('ERP');
    await input('主机地址').fill('db.example.com');
    await input('数据库名称').fill('erp');
    await input('用户名').fill('readonly');
    assert.equal(await input('端口').inputValue(), '1433');
    assert.equal(await input('连接超时（秒）').inputValue(), '30');
    assert.equal(await input('连接池大小').inputValue(), '5');
    assert.equal(await page.getByRole('checkbox', { name: '兼容低版本', exact: true }).isChecked(), false);
    await page.evaluate(() => {
      window.__agentTest.holdSchemas = true;
    });
    await page.getByRole('button', { name: '获取 Schema', exact: true }).click();
    await page.waitForFunction(() => typeof window.__agentTest.releaseSchemas === 'function');
    assert.equal(
      await page.getByRole('button', { name: '下一步', exact: true }).isDisabled(),
      true,
      'Schema discovery must finish before loading tables'
    );
    assert.equal(await page.getByRole('button', { name: '测试连接', exact: true }).isDisabled(), true);
    await input('主机地址').fill('new-db.example.com');
    await page.evaluate(() => {
      window.__agentTest.releaseSchemas(['stale_schema']);
      window.__agentTest.holdSchemas = false;
    });
    await page.locator('.schema-field .n-base-selection').click();
    assert.equal(
      await page.getByText('stale_schema', { exact: true }).count(),
      0,
      'Stale Schema response is discarded'
    );
    await page.keyboard.press('Escape');
    await page.evaluate(() => {
      window.__agentTest.holdTest = true;
    });
    await page.getByRole('button', { name: '测试连接', exact: true }).click();
    await page.waitForFunction(() => typeof window.__agentTest.releaseTest === 'function');
    await input('连接超时（秒）').fill('35');
    await input('连接超时（秒）').press('Tab');
    await page.evaluate(() => {
      window.__agentTest.releaseTest();
      window.__agentTest.holdTest = false;
    });
    await page.waitForFunction(() => !document.querySelector('.connection-status .n-button--loading'));
    assert.equal(await page.locator('.test-success').count(), 0, 'Stale successful test is discarded');
    await page.getByRole('button', { name: '获取 Schema', exact: true }).click();
    await selectSchema('sales');
    await input('连接超时（秒）').fill('30');
    await input('连接超时（秒）').press('Tab');
    if (width > 768)
      await page.locator('.wizard-content').evaluate((el) => {
        el.scrollTop = 0;
      });
    await page.waitForFunction(() => document.querySelectorAll('.n-message-wrapper').length === 0);
    await page.screenshot({ path: path.join(output, `connection-${width}.png`), fullPage: true });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth + 2), false);
    await page.getByRole('button', { name: '取消', exact: true }).click();

    await page.getByRole('button', { name: '新建数据源', exact: true }).click();
    await page.getByRole('button', { name: 'MySQL', exact: true }).click();
    await page.getByRole('button', { name: '下一步', exact: true }).click();
    assert.equal(await page.getByRole('checkbox', { name: '兼容低版本', exact: true }).count(), 0);
    assert.equal(await page.getByRole('button', { name: '获取 Schema', exact: true }).count(), 0);
    await page.close();
  }
  assert.deepEqual(errors, []);
  await writeFile(
    path.join(output, 'result.json'),
    JSON.stringify({ widths: [1440, 390], errors, status: 'passed' }, null, 2)
  );
  console.log(
    'SQL Server defaults, edit/save, Schema selection, stale response guards and MySQL form passed at 1440px and 390px.'
  );
} catch (error) {
  if (activePage && !activePage.isClosed()) {
    console.error(await activePage.locator('body').innerText());
    await activePage.screenshot({ path: path.join(output, 'failure.png'), fullPage: true });
  }
  throw error;
} finally {
  await browser.close();
}
