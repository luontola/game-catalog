// The reference picker has a table inside the spreadsheet's cells,
// so these selectors must not match its rows and cells
export const spreadsheetRow = '.spreadsheet > tbody > tr'
export const spreadsheetCell = `${spreadsheetRow} > td`

// Requests which go through the queue of the row's form (hx-sync),
// other than the requests of the form itself
export const rowQueueRequest = ':not(form)[hx-sync]'

export function getEntityInfo(row) {
    const entityType = row.dataset.entityType
    const entityId = row.dataset.entityId
    return {entityType, entityId}
}

export function focusCell(cell) {
    // In edit mode, editors mark their main form element with the attribute.
    // In view mode and for read-only cells, the cell itself is focusable.
    (cell.querySelector('[editor-entry-point]') ?? cell).focus()
}
