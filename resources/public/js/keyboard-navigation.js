import {focusCell, spreadsheetCell} from './spreadsheet-dom.js'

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
    if (row.classList.contains('editing')) {
        // The focus stays in the row, and the arrow keys move the cursor in the input fields
        return
    }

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
