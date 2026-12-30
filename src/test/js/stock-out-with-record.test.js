const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

function loadFunctions(pda) {
    const file = pda ? 'qr/saoma1.html' : 'BearingStorage/BearingStorage-out.html';
    const html = fs.readFileSync(path.join(__dirname, '../../main/resources/templates/pages', file), 'utf8');
    const names = ['getOperationTypeInChinese', 'stockOut'];
    if (pda) names.push('safeFetch', 'addBearingRecord', 'convertDepositoryIdToText');
    return names.map(name => {
        const match = html.match(new RegExp('^    (?:async )?function ' + name + '\\(.*?\\n    \\}', 'ms'));
        assert(match, name);
        return match[0];
    }).join('\n');
}

async function submit(pda, operation, status) {
    const calls = [], success = [], errors = [];
    let cleared = false, lastSubmit = false;
    const context = vm.createContext({
        console: { log() {}, error() {} },
        navigator: { onLine: true }, AbortController, setTimeout, clearTimeout, REQUEST_TIMEOUT_MS: 1000,
        toastr: { success: msg => success.push(msg), error: msg => errors.push(msg) },
        layer: { msg: msg => success.push(msg), alert: msg => errors.push(msg) },
        clearForm() { cleared = true; },
        updateLastSubmitStatus() { lastSubmit = true; },
        showResult() {}, resetScanner() {},
        async fetch(url, options) {
            calls.push({ url, body: JSON.parse(options.body) });
            if (status === 0) throw new TypeError('Failed to fetch');
            return { ok: status === 200, status, json: async () => ({ message: status === 200
                ? 'Stock-out successful' : '产品未入库，不能出库' }) };
        }
    });
    vm.runInContext(loadFunctions(pda), context);
    const result = context.stockOut('ZPA', '461', '15000', operation, 2, 2);
    assert.strictEqual(success.length, 0);
    await result;
    assert.strictEqual(success.length, status === 200 ? 1 : 0);
    assert.strictEqual(errors.length, status === 200 ? 0 : 1);
    assert.strictEqual(pda ? lastSubmit : cleared, status === 200);
    return calls;
}

(async () => {
    for (const pda of [true, false]) {
        for (const status of [200, 409, 500, 0]) {
            const calls = await submit(pda, pda ? 'stockOut' : '出库', status);
            assert.deepStrictEqual(calls, [{
                url: pda ? '/bearingInventory/stockOutWithRecord' : '/bearingInventory/stockOutForPCWithRecord',
                body: { boxText: 'ZPA', boxNumber: '461', quantityInStock: '15000',
                    operationType: '出库', depositoryId: 2, iter: 2 }
            }]);
        }
    }
    for (const [operation, type] of [['transferOut', '转出'], ['return', '返库']]) {
        const calls = await submit(true, operation, 200);
        assert.deepStrictEqual(calls.map(c => c.url), ['/bearingInventory/stockOut', '/bearingRecords']);
        assert.strictEqual(calls[1].body.transactionType, type);
    }
    console.log('PDA and PC stock-out checks passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
