package service

import (
	"testing"
	"time"
)

func TestWeeksCoverMonth(t *testing.T) {
	for y := 2020; y <= 2030; y++ {
		for m := 1; m <= 12; m++ {
			next := time.Date(y, time.Month(m), 1, 0, 0, 0, 0, shanghai)
			for w := 1; w <= 6; w++ {
				start, end, err := (Period{Filter: "week", Year: y, Month: m, Week: w}).Bounds()
				if int(next.Month()) != m {
					if err == nil {
						t.Fatal("extra week", start)
					}
					continue
				}
				if err != nil || !start.Equal(next) || !end.After(start) || weekNumber(start) != w || weekNumber(end.Add(-time.Second)) != w {
					t.Fatal(y, m, w, start, end, err)
				}
				next = end
			}
			if int(next.Month()) == m {
				t.Fatal("incomplete month", y, m)
			}
		}
	}
}

func TestInvalidPeriod(t *testing.T) {
	for _, p := range []Period{{Filter: "year"}, {Filter: "month", Year: 2025, Month: 13}, {Filter: "day", Year: 2025, Month: 2, Day: 29}, {Filter: "week", Year: 2024, Month: 1}, {Filter: "unknown", Year: 2025, Month: 1}} {
		if _, _, err := p.Bounds(); err == nil {
			t.Fatal(p)
		}
	}
}
