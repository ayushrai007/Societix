package com.societix.migration.imports;

import com.societix.migration.imports.ParallelRunCalculator.Line;

/** One stored line of a parallel comparison (SOC-203), at its position. */
record ParallelComparisonLine(int position, Line line) {}
