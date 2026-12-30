const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

function loadFunctions(pda, operation) {
    const file = pda ? 'qr/saoma1.html' : operation === '返库'
        ? 'BearingStorage/BearingStorage-return.html' : 'BearingStorage/BearingStorage-out.html';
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
    vm.runInContext(loadFunctions(pda, operation), context);
    const result = context.stockOut('ZPA', '461', '15000', operation, 2, 2);
    assert.strictEqual(success.length, 0);
    await result;
    assert.strictEqual(success.length, status === 200 ? 1 : 0);
    if (status === 200 && (operation === 'return' || operation === '返库')) {
        assert(success[0].includes('返库'));
    }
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
            const returns = await submit(pda, pda ? 'return' : '返库', status);
            assert.deepStrictEqual(returns, [{
                url: pda ? '/bearingInventory/stockReturnWithRecord' : '/bearingInventory/stockReturnForPCWithRecord',
                body: { boxText: 'ZPA', boxNumber: '461', quantityInStock: '15000',
                    operationType: '返库', depositoryId: 2, iter: 2 }
            }]);
        }
    }
    const transfer = await submit(true, 'transferOut', 200);
    assert.deepStrictEqual(transfer.map(c => c.url), ['/bearingInventory/stockOut', '/bearingRecords']);
    assert.strictEqual(transfer[1].body.transactionType, '转出');
    console.log('PDA and PC stock-out and return checks passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
