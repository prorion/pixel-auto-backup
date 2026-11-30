package main

// The phone gives up on a response after 20 seconds, while hashing a multi-gigabyte video on a hard
// disk takes longer. So the PC hashes the active batch in the background, ahead of the phone, and a
// download request for a file whose hash is not ready yet is answered at once with 503.

// wakeHasher asks the background hasher to look at the active batch again. It never blocks.
func (c *controller) wakeHasher() {
	if c.hashWake == nil {
		return
	}
	select {
	case c.hashWake <- struct{}{}:
	default:
	}
}

func (c *controller) hashLoop(done <-chan struct{}) {
	for {
		select {
		case <-done:
			return
		case <-c.hashWake:
		}
		for c.hashNext() {
			select {
			case <-done:
				return
			default:
			}
		}
	}
}

// hashNext hashes the first file of the active batch that has no hash yet. It reports whether it
// found one, so the caller keeps going until the whole batch is ready.
func (c *controller) hashNext() bool {
	c.mu.Lock()
	var next *video
	for _, v := range c.s.activeFiles() {
		if v.SHA == "" && c.hashErr[v.ID] == "" {
			copied := *v
			next = &copied
			break
		}
	}
	root := c.s.Settings.Root
	c.mu.Unlock()
	if next == nil {
		return false
	}

	var sum string
	f, err := source(root, next)
	if err == nil {
		sum, err = hashFile(f)
		f.Close()
	}

	c.mu.Lock()
	defer c.mu.Unlock()
	if err != nil {
		if c.hashErr == nil {
			c.hashErr = map[string]string{}
		}
		c.hashErr[next.ID] = err.Error()
		return true
	}
	for _, v := range c.s.Files {
		if v.ID == next.ID && v.Size == next.Size && v.ModTime == next.ModTime {
			v.SHA = sum
		}
	}
	if err := c.save(); err != nil {
		if c.hashErr == nil {
			c.hashErr = map[string]string{}
		}
		c.hashErr[next.ID] = err.Error()
	}
	return true
}

// takeHashError returns and forgets the last hashing failure for a file, so the next request tries again.
func (c *controller) takeHashError(id string) string {
	message := c.hashErr[id]
	delete(c.hashErr, id)
	return message
}
