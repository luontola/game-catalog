import {getEntityInfo, spreadsheetCell, spreadsheetRow} from './spreadsheet-dom.js'

export function enterEditMode(row, cell) {
    const {entityType, entityId} = getEntityInfo(row)
    const cellIndex = cell.cellIndex
    htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/edit`, {
        target: row,
        swap: 'outerHTML',
        values: {focusIndex: cellIndex}
    })
}

// Every request from a row's form sends all the fields of the row.
// The form's hx-sync attribute sends them one at a time, in order,
// so that an old save cannot overwrite a newer one.

function saveAndContinue(row) {
    const {entityType, entityId} = getEntityInfo(row)
    htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/save-and-continue`, {
        source: row.querySelector('form'),
        swap: 'none'
    })
}

export function saveAndExitEditMode(row, cell = null) {
    // This function can be called twice for the same row,
    // by the keyboard handler and the focus-loss handler,
    // so we must guard against duplicate form submit attempts.
    if (row.dataset.exiting === 'true') {
        return
    }
    row.dataset.exiting = 'true'

    const {entityType, entityId} = getEntityInfo(row)
    const values = {}
    if (cell) {
        values.focusIndex = cell.cellIndex
    }
    htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/save`, {
        source: row.querySelector('form'),
        target: row,
        swap: 'outerHTML',
        values
    })
}

// Autosave: a row in edit mode is saved every time one of its fields changes,
// and the row stays in edit mode. Text fields fire the change event when they
// lose focus. Scripts which change the form must dispatch a change event.
document.addEventListener('change', (e) => {
    const row = e.target.closest(`${spreadsheetRow}.editing`)
    if (!row || e.target.closest('.reference-picker')) {
        // The reference picker's search field is not part of the row's form
        return
    }
    // Wait for the focus to move, to know whether the focus is leaving the row
    setTimeout(() => {
        if (row.dataset.exiting === 'true' || !row.contains(document.activeElement)) {
            // Exiting edit mode saves the row
            return
        }
        saveAndContinue(row)
    }, 0)
})

// Exit edit mode when focus leaves the row
document.addEventListener('focusout', (e) => {
    const row = e.target.closest(`${spreadsheetRow}.editing`)
    if (!row) {
        return
    }
    // Check if the new focus target is outside the row
    setTimeout(() => {
        if (!e.target.isConnected) {
            // The focused element was removed, so the user did not move the focus.
            // The code which removed the element also sets the new focus.
            return
        }
        const newFocus = document.activeElement
        if (!row.contains(newFocus)) {
            saveAndExitEditMode(row)
        }
    }, 0)
})

// Clicking a button in some browsers (e.g. Safari) doesn't focus it,
// so the focus would leave the row, which would exit edit mode.
document.addEventListener('mousedown', (e) => {
    if (e.target.closest(`${spreadsheetRow}.editing button`)) {
        e.preventDefault()
    }
})

// Enter edit mode on double-click
document.addEventListener('dblclick', (e) => {
    const cell = e.target.closest(spreadsheetCell)
    if (!cell) {
        return
    }
    const row = cell.closest('tr')
    if (row.classList.contains('editing')) {
        // Already in edit mode
        return
    }
    enterEditMode(row, cell)
})
