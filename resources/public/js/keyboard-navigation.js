import {focusCell, spreadsheetCell} from './spreadsheet-dom.js'
import {enterEditMode, saveAndExitEditMode} from './edit-mode.js'

function isDropdownOpen(element) {
    if (element.closest('dialog[open]')) {
        return true
    }
    // When a multiselect dropdown is open, the focus is on one of its options
    try {
        return element.closest(':open') !== null
    } catch {
        return false // the browser doesn't support :open
    }
}

// Cmd-Enter adds a new row, the same as clicking the add row button
document.addEventListener('keydown', (e) => {
    if (!(e.key === 'Enter' && (e.metaKey || e.ctrlKey) && !e.altKey && !e.shiftKey)) {
        return
    }
    const button = document.querySelector('.add-row-button')
    if (!button || isDropdownOpen(e.target)) {
        return
    }
    e.preventDefault()
    if (e.repeat) {
        // Holding down the keys must not fill the table with blank rows
        return
    }
    // The new row gets the focus in the same column as the focused cell.
    // Focus loss will save any row which is in edit mode.
    const cell = e.target.closest(spreadsheetCell)
    htmx.ajax('POST', button.getAttribute('hx-post'), {
        source: button,
        values: cell ? {focusIndex: cell.cellIndex} : {}
    })
})

// Spreadsheet arrow key navigation
document.addEventListener('keydown', (e) => {
    // Don't intercept if any modifier keys are held down
    if (e.metaKey || e.ctrlKey || e.altKey || e.shiftKey) {
        return
    }

    // Determine if we're in a spreadsheet context
    const cell = e.target.closest(spreadsheetCell)
    if (!cell) {
        return
    }
    const row = cell.closest('tr')
    const inEditMode = row.classList.contains('editing')

    // Handle edit mode (both inputs and read-only cells)
    if (inEditMode) {
        if (isDropdownOpen(e.target)) {
            // Let the dropdown handle the keys, e.g. Escape only closes the dropdown
            return
        }
        if (e.key === 'Enter' && e.target.matches('button')) {
            // Let the browser click the focused button
            return
        }
        if (e.key === 'Enter' || e.key === 'F2' || e.key === 'Escape') {
            saveAndExitEditMode(row, cell)
            e.preventDefault()
            return
        }
        // For other keys in edit mode (like arrow keys in inputs), let browser handle
        return
    }

    // Handle view mode
    if (e.key === 'Enter' && e.target !== cell && e.target.matches('a[href]')) {
        // Let the browser follow the focused link
        return
    }
    if (e.key === 'Enter' || e.key === 'F2') {
        enterEditMode(row, cell)
        e.preventDefault()
        return
    }

    // Handle arrow key navigation
    let targetCell = null
    if (e.key === 'ArrowLeft') {
        targetCell = cell.previousElementSibling
    } else if (e.key === 'ArrowRight') {
        targetCell = cell.nextElementSibling
    } else if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
        const cellIndex = cell.cellIndex
        const targetRow = e.key === 'ArrowUp' ? row.previousElementSibling : row.nextElementSibling
        if (targetRow) {
            targetCell = targetRow.cells[cellIndex]
        }
    }

    if (targetCell) {
        e.preventDefault()
        focusCell(targetCell)
    }
})
