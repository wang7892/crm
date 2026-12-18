import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { mkdir } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

const { chromium } = createRequire(import.meta.url)(process.argv[2] || 'playwright');
const origin = process.env.AGENT_TEST_ORIGIN || 'http://127.0.0.1:5173';
const sample = fileURLToPath(new URL('../../../../docs/skills/sales-trend/SKILL.md', import.meta.url));
const output = 'target/ai-agent-skills';
await mkdir(output, { recursive: true });
const browser = await chromium.launch({
  executablePath: process.env.CHROME_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe',
});
const errors = [];
const info = {
  name: 'sales-trend',
  description: '按月统计销售额，分析销售趋势及环比变化。',
  triggers: ['销售趋势', '月度销售额'],
  manualOnly: false,
};
const second = {
  name: 'order-analysis',
  description: '核对销售订单',
  triggers: [],
  manualOnly: true,
};
try {
  for (const [width, role] of [
    [1366, 'admin'],
    [390, 'reader'],
  ]) {
    const page = await browser.newPage({ viewport: { width, height: 860 } });
    if (role === 'admin') await page.clock.install();
    const button = (name) => page.getByRole('button', { name, exact: true });
    const composer = page.locator('.composer-input textarea');
    let item;
    let newInvalidFile;
    let asked;
    let multiple = false;
    let alternatives = [];
    let exported;
    const calls = [];
    page.setDefaultTimeout(12000);
    page.on('pageerror', (e) => {
      errors.push(e.message);
      console.error(e);
    });
    await page.route('**/ai-agent/**', async (route) => {
      const req = route.request();
      const url = new URL(req.url());
      let data = [];
      if (url.pathname.endsWith('/query-knowledge/skills')) {
        calls.push('catalog');
        data = multiple ? [info, second, ...alternatives] : [info];
      } else if (url.pathname.endsWith('/query-knowledge')) {
        if (req.method() === 'POST') {
          const body = req.postDataJSON();
          calls.push('save');
          item = {
            ...body,
            id: 'test-skill',
            name: info.name,
            revision: body.revision + 1,
            skill: info,
            skillPath: 'sales-trend/SKILL.md',
          };
          data = item;
        } else {
          calls.push(url.searchParams.get('kind'));
          data = [item, newInvalidFile].filter(Boolean);
          if (multiple) {
            data.push({
              ...item,
              id: 'orders',
              name: second.name,
              skill: second,
              skillPath: second.name + '/SKILL.md',
            });
          }
        }
      } else if (url.pathname.endsWith('/test-skill/enabled')) {
        item.enabled = req.postDataJSON().enabled;
        item.revision++;
        data = item;
      } else if (url.pathname.endsWith('/result/export')) {
        exported = req.postDataJSON();
        return route.fulfill({
          contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
          body: 'test',
        });
      } else if (url.pathname.endsWith('/chat/stream')) {
        asked = req.postDataJSON();
        const result = {
          sessionId: 'test',
          messageId: 'message',
          answer: '查询完成',
          queryQuestion: asked.question,
          skillTemplate: 'sales-trend/assets/sales.xlsx',
          resultTable: { columns: [{ key: 'amount', label: '金额', type: 'number' }], rows: [{ amount: 1 }] },
          predictionTable: { columns: [{ key: 'amount', label: '金额', type: 'number' }], rows: [{ amount: 2 }] },
          durationMs: 123,
          sqlQueries: ['SELECT 1 AS amount'],
          processSteps: [
            {
              name: 'skill',
              summary: '手动指定技能 $sales-trend $order-analysis',
              details: [info, second].map(({ name, description }) => ({
                type: 'text',
                title: name,
                content: description,
              })),
            },
            { name: 'skill_plan', summary: '按月统计并预测' },
            { name: 'skill_reference', summary: '读取 references/规则.md' },
            { name: 'skill_tool', summary: '查询历史数据' },
            { name: 'sql_query', summary: '执行 SQL' },
            { name: 'skill_tool', summary: '生成预测' },
            { name: 'predict', summary: '按趋势预测' },
            { name: 'skill_report', summary: '按 sales.xlsx 模板导出' },
          ],
        };
        return route.fulfill({
          contentType: 'text/event-stream',
          body: 'event: result\ndata: ' + JSON.stringify(result) + '\n\n',
        });
      }
      return route.fulfill({ json: { code: 200, data } });
    });
    try {
      await page.goto(origin + '/tests/ai-agent-smoke.html?role=' + role);
      await page.waitForFunction(() => window.__agentSmokeReady, undefined, { timeout: 60000 });
      await composer.fill('今年销售趋势');
      if (width < 768) await button('聊天菜单').click();
      const sidebar = page.locator('.chat-sidebar');
      await sidebar.waitFor();
      assert.equal(await sidebar.getByText('搜索聊天', { exact: true }).count(), 0);
      assert.equal(await sidebar.locator('input').count(), 0);
      for (const name of ['新聊天', '配置']) {
        assert.ok(await sidebar.getByRole('button', { name, exact: true }).isVisible());
      }
      const skills = sidebar.getByRole('button', { name: '技能', exact: true });
      assert.ok(await skills.locator('svg[data-icon="expert"]').isVisible());
      await skills.click();
      assert.match(await page.locator('.skills .help').innerText(), /语义选择技能/);
      if (role === 'admin') {
        await page.getByText('从销售趋势示例开始').waitFor();
        assert.match(await page.locator('.sync-tip').innerText(), /skills\/<技能名>\/SKILL\.md/);
        await page.locator('.skills input[type=file]').setInputFiles(sample);
        await button('保存技能').waitFor();
        assert.match(await page.locator('.resource-hint').innerText(), /references\/.*assets\/.*tools:/s);
        assert.match(await page.locator('.markdown textarea').inputValue(), /name: sales-trend/);
        await button('保存技能').click();
        await button('用于提问').waitFor();
        assert.equal(item.kind, 'SKILL');
        assert.deepEqual(item.datasourceIds, ['CRM']);
        assert.equal(item.allDatasources, false);
        assert.equal(await page.locator('.file-path code').innerText(), 'skills/sales-trend/SKILL.md');
        assert.equal(calls[0], 'SKILL');
        assert.deepEqual(calls.slice(-2), ['save', 'SKILL']);
        await page.getByRole('checkbox', { name: '选择技能 sales-trend' }).click();
        await button('用所选技能提问').waitFor();
        await page.locator('.card-heading .n-switch').click();
        await button('已停用').waitFor();
        assert.equal(await button('已停用').isDisabled(), true);
        await button('用所选技能提问').waitFor({ state: 'hidden' });
        await page.locator('.card-heading .n-switch').click();
        await button('用于提问').waitFor();

        // Model a file edit on the server while the user has the skill open locally.
        await button('编辑').click();
        const editor = page.locator('.markdown textarea');
        await editor.fill('保留尚未保存的草稿');
        item.content += '\n使用实际订单日期。';
        item.skill = { ...info, description: '磁盘修改的销售趋势技能' };
        item.revision++;
        await page.evaluate(() => window.dispatchEvent(new Event('focus')));
        assert.equal(await editor.inputValue(), '保留尚未保存的草稿');
        await button('取消').click();
        await page.getByText(item.skill.description, { exact: true }).waitFor();
        await button('编辑').click();
        await editor.waitFor();
        assert.match(await editor.inputValue(), /使用实际订单日期。/);
        await button('取消').click();
        await page.locator('.n-drawer').waitFor({ state: 'hidden' });

        // Refocusing the tab also refreshes the list without a manual reload.
        item.skillFileError = '技能文件格式错误';
        newInvalidFile = {
          kind: 'SKILL',
          name: 'bad-skill',
          skillPath: '.organizations/200001/bad-skill/SKILL.md',
          skillFileError: '缺少描述',
        };
        await page.evaluate(() => window.dispatchEvent(new Event('focus')));
        await page.getByText('缺少描述', { exact: true }).waitFor();
        assert.equal(await button('用于提问').count(), 0);
        assert.equal(await button('编辑').count(), 0);
        assert.equal(await button('删除技能').count(), 0);
        assert.equal(await button('清理记录').count(), 0);
        assert.equal(await button('下载上次有效的 SKILL.md').count(), 1);
        assert.equal(
          await page.locator('.file-path code').last().textContent(),
          'skills/.organizations/200001/bad-skill/SKILL.md'
        );
        // Polling detects a removed file even when the tab never loses focus.
        item.skillFileMissing = true;
        item.skillFileError = '找不到 SKILL.md';
        await page.clock.fastForward(16000);
        await button('清理记录').click();
        await page.getByText(/确认清理/).waitFor();
        await button('取消').click();
        await page.getByText(/确认清理/).waitFor({ state: 'hidden' });
        newInvalidFile = undefined;
        item.skillFileError = undefined;
        item.skillFileMissing = false;
        item.skill = info;
        item.revision++;
        await page.evaluate(() => window.dispatchEvent(new Event('focus')));
        await page.getByText(info.description, { exact: true }).waitFor();
        await button('删除技能').click();
        await page.getByText(/将同步移除对应的 SKILL\.md/).waitFor();
        await button('取消').click();
        await page.getByText(/将同步移除对应的 SKILL\.md/).waitFor({ state: 'hidden' });
      } else {
        await button('用于提问').waitFor();
        assert.ok(calls.length && calls.every((call) => call === 'catalog'));
        assert.equal(await page.locator('.sync-tip').count(), 0);
        assert.equal(await button('新建技能').count(), 0);
        assert.equal(await button('编辑').count(), 0);
      }
      await button('用于提问').waitFor();
      await page.screenshot({ path: output + '/' + role + '.png' });
      await button('用于提问').click();
      await composer.waitFor();
      assert.equal(await composer.inputValue(), '$sales-trend 今年销售趋势');
      multiple = true;
      await composer.fill('/old /older 今年销售趋势');
      if (width < 768) await button('聊天菜单').click();
      await skills.click();
      await page.getByRole('checkbox', { name: '选择技能 sales-trend' }).click();
      await page.getByRole('checkbox', { name: '选择技能 order-analysis' }).click();
      await button('用所选技能提问').waitFor();
      assert.match(await page.locator('.selection').innerText(), /2\/5/);
      assert.equal(await page.locator('article.selected').count(), 2);
      await page.locator('.skills .n-spin').waitFor({ state: 'hidden' });
      assert.equal(await page.locator('.skills').evaluate((el) => el.scrollWidth > el.clientWidth + 2), false);
      await page.screenshot({ path: output + '/' + role + '-selected.png', animations: 'disabled' });
      if (role === 'reader') {
        alternatives = Array.from({ length: 4 }, (_, i) => ({ ...info, name: 'extra-' + i }));
        await button('刷新技能').click();
        const checkbox = (name) => page.getByRole('checkbox', { name: '选择技能 ' + name, exact: true });
        for (const name of ['extra-0', 'extra-1', 'extra-2']) await checkbox(name).click();
        assert.match(await page.locator('.selection').innerText(), /5\/5/);
        await checkbox('extra-3').click();
        assert.equal(await checkbox('extra-3').getAttribute('aria-checked'), 'false');
        assert.equal(await page.locator('article.selected').count(), 5);
        await button('清空').click();
        assert.equal(await page.locator('article.selected').count(), 0);
        await checkbox('sales-trend').click();
        await checkbox('order-analysis').click();
      }
      await button('用所选技能提问').click();
      assert.equal(await composer.inputValue(), '$sales-trend $order-analysis 今年销售趋势');
      await composer.press('Enter');
      await button('执行详情').click();
      assert.equal(asked.question, '$sales-trend $order-analysis 今年销售趋势');
      const skill = page.locator('.execution-drawer[open] [data-stage="skill"]');
      await skill.locator('summary').click();
      assert.match(await skill.innerText(), /销售趋势及环比变化/);
      assert.match(await skill.innerText(), /核对销售订单/);
      assert.deepEqual(await page.locator('.execution-drawer[open] .execution-step-title').allTextContents(), [
        '应用问数技能',
        '规划任务',
        '读取参考资料',
        '调用工具',
        '执行 SQL',
        '调用工具',
        '预测查询数据',
        '选择报表模板',
      ]);
      await button('关闭执行详情').click();
      assert.equal(await page.locator('.agent-result table').count(), 2);
      await page.screenshot({ path: output + '/' + role + '-result.png', animations: 'disabled' });
      const download = page.waitForEvent('download');
      await button('按模板导出 Excel').click();
      assert.equal((await download).suggestedFilename(), '查询结果.xlsx');
      assert.equal(exported.referenceMessageId, 'message');
      assert.equal(exported.skillTemplate, undefined);
      console.log('Skill workflow passed for', role, width);
    } catch (e) {
      console.error((await page.locator('body').innerText()).slice(0, 900));
      await page.screenshot({ path: output + '/failure.png' });
      throw e;
    } finally {
      await page.close();
    }
  }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
