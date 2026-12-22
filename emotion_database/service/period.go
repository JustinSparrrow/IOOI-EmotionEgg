package service

import "time"

type Period struct {
	Filter string `form:"filter"`
	Year   int    `form:"year"`
	Month  int    `form:"month"`
	Week   int    `form:"week"`
	Day    int    `form:"day"`
}

func mondayOffset(t time.Time) int { return (int(t.Weekday()) + 6) % 7 }

func weekNumber(t time.Time) int {
	first := t.AddDate(0, 0, 1-t.Day())
	return 1 + (t.Day()-1+mondayOffset(first))/7
}

// 月首和月末的周都裁剪至当月，避免 ISO 周年跨年跳号。
func (p Period) Bounds() (time.Time, time.Time, error) {
	var zero time.Time
	if p.Year < 1 || p.Year > 9999 {
		return zero, zero, ErrInvalid
	}
	if p.Filter == "year" {
		first := time.Date(p.Year, 1, 1, 0, 0, 0, 0, shanghai)
		return first, first.AddDate(1, 0, 0), nil
	}
	if p.Month < 1 || p.Month > 12 {
		return zero, zero, ErrInvalid
	}
	first := time.Date(p.Year, time.Month(p.Month), 1, 0, 0, 0, 0, shanghai)
	next := first.AddDate(0, 1, 0)
	switch p.Filter {
	case "month":
		return first, next, nil
	case "week":
		if p.Week < 1 || p.Week > 6 {
			return zero, zero, ErrInvalid
		}
		start := first.AddDate(0, 0, 7*(p.Week-1)-mondayOffset(first))
		if !start.Before(next) {
			return zero, zero, ErrInvalid
		}
		end := start.AddDate(0, 0, 7)
		if start.Before(first) {
			start = first
		}
		if end.After(next) {
			end = next
		}
		return start, end, nil
	case "day":
		if p.Day < 1 || p.Day > 31 {
			return zero, zero, ErrInvalid
		}
		start := first.AddDate(0, 0, p.Day-1)
		if start.Before(next) {
			return start, start.AddDate(0, 0, 1), nil
		}
	}
	return zero, zero, ErrInvalid
}
